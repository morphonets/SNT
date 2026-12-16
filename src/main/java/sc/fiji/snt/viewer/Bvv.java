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

import bdv.spimdata.XmlIoSpimDataMinimal;
import bdv.tools.InitializeViewerState;
import bdv.tools.brightness.ConverterSetup;
import bdv.tools.transformation.TransformedSource;
import bdv.util.AxisOrder;
import bdv.viewer.SourceAndConverter;
import mpicbg.spim.data.generic.AbstractSpimData;
import bdv.viewer.Source;
import bdv.viewer.animate.SimilarityTransformAnimator;
import bvv.core.BigVolumeViewer;
import bvv.core.VolumeViewerFrame;
import bvv.core.VolumeViewerPanel;
import bvv.vistools.*;
import ij.ImagePlus;
import net.imagej.ImgPlus;
import net.imagej.axis.Axes;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.RealPoint;
import net.imglib2.RealRandomAccessible;
import net.imglib2.img.array.ArrayImgFactory;
import net.imglib2.img.display.imagej.ImageJFunctions;
import net.imglib2.interpolation.randomaccess.ClampingNLinearInterpolatorFactory;
import net.imglib2.loops.LoopBuilder;
import net.imglib2.realtransform.AffineTransform3D;
import net.imglib2.realtransform.RealViews;
import net.imglib2.type.numeric.ARGBType;
import net.imglib2.type.numeric.RealType;
import net.imglib2.view.Views;
import org.jdom2.JDOMException;
import org.scijava.command.CommandService;
import org.scijava.util.ColorRGB;
import sc.fiji.snt.*;
import sc.fiji.snt.analysis.graph.DirectedWeightedGraph;
import com.formdev.flatlaf.extras.FlatSVGIcon;
import sc.fiji.snt.gui.*;
import sc.fiji.snt.gui.cmds.BvvRenderingOptionsCmd;
import sc.fiji.snt.util.*;

import javax.swing.*;
import java.awt.*;
import java.awt.event.*;
import java.awt.geom.Path2D;
import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.List;

/**
 * Support for Big Volume Viewer.
 **/
public class Bvv extends AbstractBigViewer {

    static { net.imagej.patcher.LegacyInjector.preinit(); } // required for _every_ class that imports ij. classes

    /**
     * Minimum normalized (0-1, see {@link BvvUtils#peakValue}) intensity for a ray-max result to be treated as a
     * genuine hit on visible signal rather than background/noise. Below this, {@link #findClickRayMaxima()} widens/
     * escalates the search radius instead of accepting the point: a window can contain *some* nonzero sample without
     * containing the structure actually being clicked
     */
    private static final double PEAK_SIGNIFICANCE = 0.2;
    /**
     * Soft time budget for a whole click pick. Once spent, no further pass (or level) is started, but a window scan
     * in progress is completed: after the first cold tile read the rest of a window is cheap, and a truncated scan
     * returns a misleading peak
     */
    private static final long PICK_BUDGET_NANOS = 100_000_000L;
    /** Hard cap for a pick: only a stalled read should hit it, in which case a scan is cut mid-window */
    private static final long PICK_HARD_CAP_NANOS = 500_000_000L;
    /** Minimum time left for the whole-ray pass, even if earlier passes used up the budget (its coarse scan is cheap) */
    private static final long PICK_FULL_RAY_GRACE_NANOS = 50_000_000L;
    /** Levels skipped per step when refining a coarse peak towards the rendering level */
    private static final int REFINE_LEVEL_STEP = 2;

    /**
     * Returns the most recently created {@link Bvv} instance, or {@code null}
     * if none has been created yet. Convenience accessor for scripts.
     *
     * @return the last initialised Bvv, or {@code null}
     */
    public static Bvv getInstance() {
        return (lastInstance instanceof Bvv b) ? b : null;
    }

    // snt, cal, dims, calUnit, renderedTrees, datasetPaths, markerManager: inherited from AbstractBigViewer

    private final BvvOptions options;
    private JToggleButton slabAnnotationsToggle; // Slab Annotations toggle injected into BookmarkManager's toolbar
    private AnnotationOverlay annotationOverlay;
    private SceneOverlay sceneOverlay;
    private BigVolumeViewer currentBvv;
    private BvvHandle bvvHandle;
    private Tracer tracer;
    private final List<BvvMultiSource> multiSources = new ArrayList<>(); // grouped multi-channel/multi-image sources
    // Streamed sources shown by this viewer exactly as handed to BVV. The sources BVV keeps in its own state are
    // wrapped (e.g., transformed), so their cell caches cannot be recognized from there when disposing. Held weakly,
    // so that a source BVV has dropped (e.g., a replaced secondary layer) is not kept alive by this set
    private final java.util.Set<SourceAndConverter<?>> streamedSources = java.util.Collections
            .synchronizedSet(java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));
    // Tracks the group last added by displayData(true) (i.e. showSecondaryData()), so a reload
    // replaces it (in both the viewer and multiSources) instead of stacking a duplicate
    private BvvMultiSource secondaryLayerSource;
    private JComponent sceneControlsCard; // Stored for card reordering in CardPanel
    private JComponent sntAnnotationsCard; // Stored for card reordering in CardPanel
    private final ChannelUnmixingCard unmixingCard = new ChannelUnmixingCard(this); // extracted unmixing UI
    private static final long CENTER_ANIMATION_DURATION_MS = 250;

    // Tracing-click recenter gating (see registerRecenterListener). Strategy is stored on
    // renderingOptions.strategy (see AbstractBigViewer.RecenterStrategy) rather than a field here, so
    // it can be exposed/toggled from the toolbar (see sntToolbar())
    // Physical (world-space) radius, in Z-voxels, within which a clicked point is considered "close
    // enough" to the focal plane that recentering would add nothing but disruption. Expressed in
    // physical units rather than as a fraction of nearClip: nearClip is a *fixed* viewer-space
    // (screen-pixel) quantity, while the viewer-space Z of a given physical point scales with the
    // live zoom level (BVV/BDV transforms are uniform similarities, so Z scales with zoom just like
    // X/Y). Comparing against a fraction of nearClip directly meant the same physical distance read
    // as "close" at low zoom (small transform scale) and "far" at high zoom
    private static final double RECENTER_SKIP_RADIUS_VOXELS = 15;
    // Extra buffer (beyond the recenter animation's own duration) given to BVV's tile streaming to catch
    // up with the new focal region before ray-max sampling is trusted again
    private static final long RECENTER_SETTLE_BUFFER_MS = 150;

    private MouseEvent lastPositionEvent;
    private double[] lastPosition;

    /**
     * Constructor for standalone BVV instance.
     */
    public Bvv() {
        this(null); // standalone viewer
    }

    /**
     * Constructor for assembling a BVV instance tethered to SNT.
     *
     * @param snt the snt instance providing paths and imagery to be rendered
     */
    public Bvv(final SNT snt) {
        super(snt); // sets this.snt and AbstractBigViewer.lastInstance
        BvvProfiler.startIfEnabled();
        if (snt != null) {
            if (snt.getUI() != null) snt.getUI().setBvv(this);
            if (renderingOptions != null) {
                renderingOptions.displayCustomPathColors = snt.getPrefs().getDisplayCustomPathColors();
            }
        }
        options = bvv.vistools.Bvv.options();
        options.preferredSize(BvvUtils.DEFAULT_WINDOW_SIZE, BvvUtils.DEFAULT_WINDOW_SIZE);
        options.frameTitle("SNT BVV");
        options.cacheBlockSize(BvvUtils.GPU_BLOCK_SIZE); // GPU cache tile size
        options.maxCacheSizeInMB(BvvUtils.effectiveCacheMB(1, false));
        BvvUtils.applyRenderQuality(options); // render size, time budget and dithering of the user's preset
    }

    private double[] getClickedPosition(final MouseEvent e) {
        // A null event means "live cursor" (e.g., G key, Edit Mode): never cached, as null would otherwise match
        // lastPositionEvent (also null) and return a stale position
        if (e == null) return getClickedPosition((java.awt.Point) null);
        if (e == lastPositionEvent) return lastPosition; // same physical click, already computed
        lastPositionEvent = e;
        // Use the event's own coordinates: the pointer may have moved by the time we get here
        lastPosition = getClickedPosition(eventPointInDisplay(e));
        return lastPosition;
    }

    /** The viewer panel, also during show(), when currentBvv has not been assigned yet but the handle exists */
    private VolumeViewerPanel panelOrHandle() {
        final VolumeViewerPanel vp = getViewerPanel();
        if (vp != null) return vp;
        return bvvHandle == null ? null : bvvHandle.getViewerPanel();
    }

    // Profiling only (-Dsnt.profile=true): interval between rendered frames, i.e., how smooth the view feels
    private bdv.viewer.TransformListener<AffineTransform3D> frameProfileListener;
    private volatile long lastFrameNs;

    private void startFrameProfiling() {
        if (!BvvProfiler.isEnabled() || frameProfileListener != null) return;
        final VolumeViewerPanel vp = panelOrHandle();
        if (vp == null) return;
        frameProfileListener = t -> {
            final long now = System.nanoTime();
            final long last = lastFrameNs;
            lastFrameNs = now;
            // Longer gaps are idle time (nothing was changing), not frames
            if (last == 0L || now - last > 2_000_000_000L) return;
            BvvProfiler.stop("render.frame interval", last);
            if (now - last > 100_000_000L) BvvProfiler.stop("render.gap >100 ms", last);
        };
        vp.renderTransformListeners().add(frameProfileListener);
    }

    private void stopFrameProfiling() {
        final VolumeViewerPanel vp = panelOrHandle();
        if (vp != null && frameProfileListener != null) vp.renderTransformListeners().remove(frameProfileListener);
        frameProfileListener = null;
    }

    /** Event coordinates in the display component's space (null if unavailable) */
    private java.awt.Point eventPointInDisplay(final MouseEvent e) {
        final VolumeViewerPanel vp = getViewerPanel();
        if (vp == null || e.getComponent() == null) return null;
        return javax.swing.SwingUtilities.convertPoint(e.getComponent(), e.getPoint(),
                vp.getDisplay().getComponent());
    }

    private double[] getClickedPosition(final java.awt.Point screenPt) {
        // Use ray-maxima for accurate Z; fall back to focal-plane if ray misses.
        final double[] peak = findClickRayMaxima(screenPt);
        if (peak != null) {
            return peak;
        }
        // Ray-max found nothing usable (e.g. no signal within the search radius, or the mouse
        // position was transiently unavailable see findClickRay()'s use of Component#getMousePosition(),
        // which can intermittently return null!?. The fallback below reaches into BVV/BDV's own mouse-coordinate
        // and source-transform machinery, which can throw under those same transient conditions; wrapped
        // in try/catch so that failure surfaces as a message/log line instead of silently aborting
        // mouseClicked() with no trace of what happened.
        try {
            final RealPoint pos = new RealPoint(3);
            getViewer().getViewer().getGlobalMouseCoordinates(pos);
            final double x = pos.getDoublePosition(0);
            final double y = pos.getDoublePosition(1);
            // Validate X and Y against the source's world-space bounding box.
            // Only XY are checked: Z is derived from the intensity peak along the
            // ray and needs no range check. Out-of-range XY indicates the view was
            // obliquely rotated, making coordinate recovery unreliable.
            if (dims != null && cal != null) {
                final bdv.viewer.SourceAndConverter<?> currentSac = getViewer().getViewer().state().getCurrentSource();
                if (currentSac != null) {
                    final AffineTransform3D t = new AffineTransform3D();
                    currentSac.getSpimSource().getSourceTransform(0, 0, t);
                    double minX = Double.MAX_VALUE, maxX = -Double.MAX_VALUE;
                    double minY = Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
                    final double[] corner = new double[3];
                    final double[] world = new double[3];
                    for (int i = 0; i < 8; i++) {
                        corner[0] = (i & 1) == 0 ? 0 : dims[0] - 1;
                        corner[1] = (i & 2) == 0 ? 0 : dims[1] - 1;
                        corner[2] = (i & 4) == 0 ? 0 : dims[2] - 1;
                        t.apply(corner, world);
                        minX = Math.min(minX, world[0]);
                        maxX = Math.max(maxX, world[0]);
                        minY = Math.min(minY, world[1]);
                        maxY = Math.max(maxY, world[1]);
                    }
                    if (x < minX || x > maxX || y < minY || y > maxY) {
                        showViewerBanner("Outside image bounds: Align view to a principal axis and retry");
                        return null;
                    }
                }
            }
            // Not a message (would fire too often to be useful as a pop-up): logged so the fallback
            // path is diagnosable without being intrusive during otherwise-normal tracing
            SNTUtils.log("BVV: ray-max found no peak near the clicked point; using focal-plane position");
            return pos.positionAsDoubleArray();
        } catch (final Exception ex) {
            showViewerBanner("Could not resolve a position for this click; please click again");
            SNTUtils.log("BVV: getClickedPosition() fallback failed (" + ex.getMessage() + ")");
            return null;
        }
    }

    /**
     * Displays the BVV viewer with the specified image.
     *
     * @param <T>         the numeric type of the image data
     * @param img         the image data to display
     * @param calibration optional calibration values for x, y, z dimensions. If null, defaults to {1, 1, 1}
     * @return the BvvSource representing the displayed image
     */
    @SuppressWarnings("unused")
    public <T extends RealType<T>> BvvSource show(final RandomAccessibleInterval<T> img, final double... calibration) {
        if (img.numDimensions() < 3)
            throw new IllegalArgumentException("BVV requires 3D volumetric data but the image has only "
                    + img.numDimensions() + " dimension(s). 2D images are not supported.");
        cal = (calibration == null) ? new double[]{1, 1, 1} : calibration;
        dims = new long[]{img.dimension(0), img.dimension(1), img.dimension(2)};
        final BvvOptions opt = (bvvHandle != null ? bvv.vistools.Bvv.options().addTo(bvvHandle) : options);
        calUnit = "pixel";
        final BvvStackSource<?> source = showCalibratedSource(img, "SNT Bvv", cal, "pixel", opt);
        if (bvvHandle == null) bvvHandle = source.getBvvHandle();
        attachControlPanel(source);
        multiSources.add(new BvvMultiSource(source));
        return source;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public <T extends RealType<T>> BvvSource show(final ImgPlus<T> rawImgPlus) {
        // Idempotent: no-op for images already in X, Y, Z, [C], [T] order (e.g., from resolvePathToSource)
        final ImgPlus<T> imgPlus = (ImgPlus<T>) ImgUtils.normalizeToXYZ((ImgPlus) rawImgPlus);
        // BVV is a volume viewer: reject images that have no Z dimension.
        // Even multichannel 2D images are unsupported: each hypersliced channel
        // would be a 2D RAI, causing an ArrayIndexOutOfBoundsException inside
        // BVV's VolumeTextureU8.init when it tries to access dimension(2).
        final int zDim = imgPlus.dimensionIndex(Axes.Z);
        if (zDim < 0 || imgPlus.dimension(zDim) <= 1) {
            throw new IllegalArgumentException(
                    "BVV requires 3D volumetric data but '" +
                            (imgPlus.getName() != null ? imgPlus.getName() : "image") + "' appears to be a 2D image.");
        }
        // Multichannel: use native hyperSlice path to avoid the Views.permute →
        // ImageJFunctions.wrap dimension-ordering bug that offsets channels.
        final int chDim = imgPlus.dimensionIndex(Axes.CHANNEL);
        if (chDim >= 0 && imgPlus.dimension(chDim) > 1) {
            final BvvMultiSource multi = showImgPlusMultiChannel(imgPlus);
            return multi.getLeader();
        }
        // Single-channel path
        cal = new double[Math.min(3, imgPlus.numDimensions())];
        dims = new long[]{imgPlus.dimension(0), imgPlus.dimension(1), imgPlus.dimension(2)};
        for (int d = 0; d < cal.length; d++) {
            cal[d] = imgPlus.averageScale(d);
        }
        BvvUtils.checkVolumeSize(dims[0], dims[1], dims[2]);
        final String title = (imgPlus.getName() != null && !imgPlus.getName().isBlank())
                ? imgPlus.getName() : "SNT Bvv";
        // Extract unit from X axis metadata
        final net.imagej.axis.CalibratedAxis xAxis = imgPlus.numDimensions() > 0
                ? imgPlus.axis(0) : null;
        final String unit = (xAxis != null && xAxis.unit() != null) ? xAxis.unit() : "pixel";
        final BvvOptions opt = (bvvHandle != null ? bvv.vistools.Bvv.options().addTo(bvvHandle) : options);
        // Use showCalibratedSource so the unit propagates to the scale bar renderer
        calUnit = BoundingBox.sanitizedUnit(unit);
        // After normalization a remaining 4th axis can only be T (last)
        final int nT = numTimepoints(imgPlus);
        final BvvStackSource<?> source = (nT > 1)
                ? showCalibratedSource(imgPlus, title, cal, unit, nT, opt)
                : showCalibratedSource(imgPlus, title, cal, unit, opt);
        if (bvvHandle == null) bvvHandle = source.getBvvHandle();
        attachControlPanel(source);
        multiSources.add(new BvvMultiSource(source));
        return source;
    }

    /** Number of frames of a normalized (X, Y, Z, [C], [T]) image, or 1 if it has no T axis */
    private static int numTimepoints(final ImgPlus<?> imgPlus) {
        final int tDim = imgPlus.dimensionIndex(Axes.TIME);
        return (tDim >= 0) ? (int) imgPlus.dimension(tDim) : 1;
    }

    /**
     * Displays a multichannel {@link ImgPlus} by extracting each channel as an
     * independent 3D XYZ source via {@link Views#hyperSlice}, avoiding the
     * dimension-ordering ambiguity of {@link net.imglib2.img.display.imagej.ImageJFunctions#wrap}.
     * Mirrors the logic of {@link #showImagePlusMultiChannel(ImagePlus)}.
     */
    private <T extends RealType<T>> BvvMultiSource showImgPlusMultiChannel(final ImgPlus<T> imgPlus) {
        final int chDim = imgPlus.dimensionIndex(Axes.CHANNEL);
        final int nC = (int) imgPlus.dimension(chDim);
        final int zDimIdx = imgPlus.dimensionIndex(Axes.Z);

        // Spatial calibration from axis metadata (X, Y, Z in that order)
        final double sx = imgPlus.averageScale(imgPlus.dimensionIndex(Axes.X));
        final double sy = imgPlus.averageScale(imgPlus.dimensionIndex(Axes.Y));
        final double sz = zDimIdx >= 0 ? imgPlus.averageScale(zDimIdx) : 1.0;
        cal = new double[]{sx, sy, sz};
        final long nZ = zDimIdx >= 0 ? imgPlus.dimension(zDimIdx) : 1;
        dims = new long[]{imgPlus.dimension(imgPlus.dimensionIndex(Axes.X)),
                imgPlus.dimension(imgPlus.dimensionIndex(Axes.Y)), nZ};
        BvvUtils.checkVolumeSize(dims[0], dims[1], nZ);

        final int nT = numTimepoints(imgPlus);
        final String imageName = (imgPlus.getName() != null && !imgPlus.getName().isBlank())
                ? imgPlus.getName() : "SNT Bvv";

        // Extract unit from X axis metadata for scale bar
        final net.imagej.axis.CalibratedAxis xAxis = imgPlus.axis(imgPlus.dimensionIndex(Axes.X));
        final String unit = (xAxis != null && xAxis.unit() != null && !xAxis.unit().isBlank())
                ? xAxis.unit() : "pixel";

        // Shared option builder: produces the log and handles prefs/blockSize.
        // No sourceTransform here, calibration is baked into each CalibratedSource.
        final BvvOptions baseOpt = configureBvvOptionsForImage(nZ, nC)
                .axisOrder(AxisOrder.XYZ);

        final boolean hasExistingWindow = bvvHandle != null;
        BvvStackSource<?> leaderSource = null;
        final List<BvvStackSource<?>> followerSources = new ArrayList<>();

        for (int c = 0; c < nC; c++) {
            // Extract this channel as a pure 3D XYZ RAI: no dimension-order ambiguity
            final RandomAccessibleInterval<T> channelRai = Views.hyperSlice(imgPlus, chDim, c);
            final String chTitle = imageName + " (Ch" + (c + 1) + ")";
            final BvvOptions chOpt = (!hasExistingWindow && leaderSource == null)
                    ? baseOpt
                    : baseOpt.addTo(bvvHandle != null ? bvvHandle : leaderSource.getBvvHandle());
            final BvvStackSource<?> chSource = (nT > 1)
                    ? showCalibratedSource(channelRai, chTitle, cal, unit, nT, chOpt)
                    : showCalibratedSource(channelRai, chTitle, cal, unit, chOpt);

            if (leaderSource == null) {
                leaderSource = chSource;
                if (!hasExistingWindow) {
                    bvvHandle = chSource.getBvvHandle();
                    final BigVolumeViewer bvv2 = ((BvvHandleFrame) bvvHandle).getBigVolumeViewer();
                    // initTransform using canvas dimensions (not frame size which includes card panel)
                    SwingUtilities.invokeLater(() -> {
                        final int cw = bvv2.getViewer().getDisplay().getWidth();
                        final int ch = bvv2.getViewer().getDisplay().getHeight();
                        InitializeViewerState.initTransform(cw > 0 ? cw : 512, ch > 0 ? ch : 512,
                                false, bvv2.getViewer().state());
                    });
                    final int vpW = bvvHandle.getViewerPanel().getWidth();
                    final double[] cam = BvvUtils.computeCamParams(sx, sy, sz, nZ, Math.max(dims[0], dims[1]), vpW);
                    applyInitialCamParams(chSource, cam);
                }
            } else {
                followerSources.add(chSource);
            }
        }

        // Initialize brightness from data percentiles for all channels just added.
        // attachControlPanel only runs for the first window; subsequent volumes
        // added to an existing viewer would otherwise keep BVV's 0-65535 default.
        assert bvvHandle != null;
        final BigVolumeViewer bvvForInit = ((BvvHandleFrame) bvvHandle).getBigVolumeViewer();
        initBrightnessOrRestore(bvvForInit.getViewer().state(), bvvForInit.getViewer().getConverterSetups(),
                imageName, imageName, "BVV");

        // Group assignment: must run after all channels are added
        final int groupIdx = multiSources.size();
        final int startIdx = bvvHandle.getViewerPanel().state().getSources().size() - (followerSources.size() + 1);
        assignToNamedGroup(imageName, groupIdx, startIdx, followerSources.size() + 1, bvvHandle.getViewerPanel());
        final BvvMultiSource multi = new BvvMultiSource(leaderSource, followerSources);
        multiSources.add(multi);
        addUnmixingCard(multi, imageName, null);
        return multi;
    }

    /**
     * Displays a list of {@link ImagePlus} volumes, each as a {@link BvvMultiSource}
     * (multichannel images have their channels grouped and transformed together).
     * All images are added to the same BVV window.
     *
     * @param imps the images to display
     * @return list of {@link BvvMultiSource}, one per image
     */
    private List<BvvMultiSource> showImagePlus(final List<ImagePlus> imps) {
        final List<BvvMultiSource> results = new ArrayList<>();
        for (final ImagePlus imp : imps) {
            showImagePlus(imp); // always appends to multiSources (single- and multichannel paths)
            results.add(multiSources.getLast());
        }
        return results;
    }

    /**
     * Displays a list of {@link ImgPlus} volumes, each as a {@link BvvMultiSource}.
     * Calibration (pixel sizes) is read automatically from each {@link ImgPlus}'s
     * metadata. All images are added to the same BVV window.
     *
     * @param <T>  the numeric type of the image data
     * @param imgs the volumes to display
     * @return list of {@link BvvMultiSource}, one per volume, in input order
     */
    private <T extends RealType<T>> List<BvvMultiSource> showImgPlus(final List<ImgPlus<T>> imgs) {
        final List<BvvMultiSource> results = new ArrayList<>();
        for (final ImgPlus<T> img : imgs) {
            final int sizeBefore = multiSources.size();
            // BvvFunctions.show() always returns BvvStackSource; cast is safe
            final BvvStackSource<?> src = (BvvStackSource<?>) show(img);
            if (multiSources.size() > sizeBefore) {
                // show(img) routed through showImagePlusMultiChannel: group assignment
                // and multiSources entry were already handled: just collect the result
                results.add(multiSources.getLast());
            } else {
                // Single-channel path: manage group and multiSources here
                final int groupIdx = multiSources.size();
                final int srcIdx = bvvHandle.getViewerPanel().state().getSources().size() - 1;
                final String title = img.getName() != null && !img.getName().isBlank() ? img.getName() : "SNT Bvv";
                assignToNamedGroup(title, groupIdx, srcIdx, 1, bvvHandle.getViewerPanel());
                final BvvMultiSource multi = new BvvMultiSource(src);
                multiSources.add(multi);
                results.add(multi);
            }
        }
        return results;
    }

    /**
     * Displays a list of {@link RandomAccessibleInterval} volumes, each as a
     * {@link BvvMultiSource}. All volumes are added to the same BVV window.
     *
     * @param <T>          the numeric type
     * @param imgs         the volumes to display
     * @param calibrations per-image calibration arrays (x, y, z pixel sizes);
     *                     may be {@code null} to use defaults of {1,1,1}
     * @return list of {@link BvvMultiSource}, one per volume
     */
    public <T extends RealType<T>> List<BvvMultiSource> show(
            final List<RandomAccessibleInterval<T>> imgs,
            final List<double[]> calibrations) {
        final List<BvvMultiSource> results = new ArrayList<>();
        for (int i = 0; i < imgs.size(); i++) {
            final double[] thisCal = (calibrations != null && i < calibrations.size()) ? calibrations.get(i) : null;
            this.cal = (thisCal == null) ? new double[]{1, 1, 1} : thisCal;
            this.dims = new long[]{imgs.get(i).dimension(0), imgs.get(i).dimension(1), imgs.get(i).dimension(2)};
            final BvvOptions chOpt = bvvHandle != null
                    ? bvv.vistools.Bvv.options().addTo(bvvHandle) : options;
            @SuppressWarnings({"unchecked", "rawtypes"})
            final BvvStackSource<?> src = showCalibratedSource(
                    (net.imglib2.RandomAccessibleInterval) imgs.get(i), "SNT Bvv " + (i + 1),
                    this.cal, "pixel", chOpt);
            if (bvvHandle == null) bvvHandle = src.getBvvHandle();
            final BvvMultiSource multi = new BvvMultiSource(src);
            multiSources.add(multi);
            results.add(multi);
        }
        return results;
    }

    /**
     * Returns all {@link BvvMultiSource} groups currently managed by this viewer.
     * This includes multichannel images and any grouped multi-image sources.
     *
     * @return unmodifiable list of {@link BvvMultiSource} groups
     */
    @SuppressWarnings("unused")
    public List<BvvMultiSource> getMultiSources() {
        return Collections.unmodifiableList(multiSources);
    }

    /**
     * Script-friendly method for setting per-channel colors
     *
     * @param colorNames color representations (HTML/css values, or hex)
     * @see #setChannelColors(Color...)
     */
    @SuppressWarnings("unused")
    public void setChannelColors(final String... colorNames) {
        setChannelColors(Arrays.stream(colorNames).map(SNTColor::fromString).toArray(Color[]::new));
    }

    /**
     * Sets per-channel colors for a specific source group. Each color is applied
     * to the corresponding channel in order; extra colors are ignored, and channels
     * without a supplied color are left unchanged.
     * Typical script usage:
     * <pre>
     *   def bvv = Bvv.open([reference, moving])
     *   bvv.setChannelColors(bvv.getMultiSources().get(0), Color.RED, Color.GREEN, Color.BLUE)
     * </pre>
     *
     * @param group  the target source group, obtained from {@link #getMultiSources()}
     * @param colors one color per channel, in channel order
     */
    @SuppressWarnings("unused")
    public void setChannelColors(final BvvMultiSource group, final Color... colors) {
        if (colors == null || colors.length == 0 || bvvHandle == null) return;
        applyChannelColors(group, colors);
        repaint();
    }

    private void applyChannelColors(final BvvMultiSource group, final Color... colors) {
        final List<ConverterSetup> setups = getConverterSetups(group);
        for (int i = 0; i < Math.min(colors.length, setups.size()); i++) {
            if (colors[i] != null)
                setups.get(i).setColor(new ARGBType(colors[i].getRGB()));
        }
    }

    /**
     * Sets per-channel colors across all source groups, assigning colors
     * sequentially by global channel order across all groups. For example,
     * with two 3-channel images and colors [R, G, B, C, M, Y], image 1 gets
     * R/G/B and image 2 gets C/M/Y. With a single multichannel image or a
     * dataset where each setup is its own group (e.g. IMS), colors are assigned
     * one-to-one in load order.
     * <p>
     * To apply the same color pattern to every group independently, call
     * {@link #setChannelColors(BvvMultiSource, Color...)} per group.
     * </p>
     * Typical script usage:
     * <pre>
     *   def bvv = Bvv.open(img)
     *   bvv.setChannelColors(Color.RED, Color.GREEN, Color.BLUE)
     * </pre>
     *
     * @param colors colors assigned sequentially across all channels in all groups
     */
    public void setChannelColors(final Color... colors) {
        if (colors == null || colors.length == 0 || bvvHandle == null) return;
        int colorIdx = 0;
        for (final BvvMultiSource group : multiSources) {
            final List<ConverterSetup> setups = getConverterSetups(group);
            for (int i = 0; i < setups.size() && colorIdx < colors.length; i++, colorIdx++) {
                if (colors[colorIdx] != null)
                    setups.get(i).setColor(new ARGBType(colors[colorIdx].getRGB()));
            }
        }
        repaint();
    }

    /**
     * Sets the display range (min/max intensity) for all channels of a specific
     * source group.
     *
     * @param group the target source group, obtained from {@link #getMultiSources()}
     * @param min   the minimum intensity value (maps to black)
     * @param max   the maximum intensity value (maps to full color)
     */
    @SuppressWarnings("unused")
    public void setDisplayRange(final BvvMultiSource group, final double min, final double max) {
        if (bvvHandle == null) return;
        for (final ConverterSetup setup : getConverterSetups(group))
            setup.setDisplayRange(min, max);
        repaint();
    }

    /**
     * Returns the {@link ConverterSetup} list for all channels in a
     * {@link BvvMultiSource}, in source order. Uses {@link bvv.vistools.BvvHandle#getConverterSetups()}
     * to look up each setup directly by its {@link bdv.viewer.SourceAndConverter}.
     */
    private List<ConverterSetup> getConverterSetups(final BvvMultiSource group) {
        if (bvvHandle == null) return Collections.emptyList();
        try {
            final bdv.viewer.ConverterSetups converterSetups = bvvHandle.getConverterSetups();
            final List<ConverterSetup> result = new ArrayList<>();
            for (final BvvStackSource<?> src : group.getSources()) {
                for (final bdv.viewer.SourceAndConverter<?> sac : src.getSources()) {
                    final ConverterSetup setup = converterSetups.getConverterSetup(sac);
                    if (setup != null) result.add(setup);
                }
            }
            return result;
        } catch (final Exception ex) {
            SNTUtils.log("Could not retrieve converter setups: " + ex.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * Convenience factory: creates a standalone BVV viewer and displays one or more
     * {@link ImagePlus} volumes in one step. Multichannel images have their channels
     * grouped and transformed together.
     * <p>
     * Equivalent to:
     * <pre>
     *   Bvv bvv = new Bvv();
     *   bvv.show(imp); // single image
     *   bvv.show(Arrays.asList(ref, moving)); // multiple images
     * </pre>
     * Typical Groovy/PySNT usage:
     * <pre>
     *   def bvv = Bvv.open(imp)               // single image
     *   def bvv = Bvv.open(reference, moving) // multiple images
     * </pre>
     *
     * @param imps one or more images to display; all are added to the same BVV window
     * @return the fully initialised {@link Bvv} instance
     * @throws IllegalArgumentException if an image type is unsupported (COLOR_256)
     */
    public static Bvv open(final ImagePlus... imps) {
        final Bvv bvv = new Bvv();
        bvv.showImagePlus(Arrays.asList(imps));
        return bvv;
    }

    /**
     * Convenience factory: creates a standalone BVV viewer and displays one or more
     * {@link ImgPlus} volumes in one step. Calibration (pixel sizes) is read
     * automatically from each {@link ImgPlus}'s metadata.
     * <p>
     * Equivalent to:
     * <pre>
     *   Bvv bvv = new Bvv();
     *   bvv.show(img);  // single image
     * </pre>
     * Typical Groovy/PySNT usage:
     * <pre>
     *   def bvv = Bvv.open(imgPlus)
     *   def bvv = Bvv.open(imgPlus1, imgPlus2)
     * </pre>
     *
     * @param <T>  the numeric type of the image data
     * @param imgs one or more volumes to display; all are added to the same BVV window
     * @return the fully initialised {@link Bvv} instance
     */
    @SafeVarargs
    public static <T extends RealType<T>> Bvv open(final ImgPlus<T>... imgs) {
        final Bvv bvv = new Bvv();
        bvv.showImgPlus(Arrays.asList(imgs));
        return bvv;
    }

    /**
     * Script friendly convenience factory: creates a standalone BVV viewer and
     * displays a list of images in one step. Accepts any mix of {@link ImagePlus},
     * {@link ImgPlus}, or {@link RandomAccessibleInterval} objects.
     * <p>
     * Typical Groovy/PySNT usage:
     * <pre>
     *   def bvv = Bvv.open([reference, moving])
     *   def bvv = Bvv.open(myImageList)
     * </pre>
     *
     * @param imgs the images to display; all are added to the same BVV window.
     *             Each element must be an {@link ImagePlus}, {@link ImgPlus},
     *             or {@link RandomAccessibleInterval}
     * @return the fully initialised {@link Bvv} instance
     * @throws IllegalArgumentException if any element is null or of an
     *                                  unsupported type
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static Bvv open(final List<?> imgs) {
        final Bvv bvv = new Bvv();
        for (final Object item : imgs) {
            switch (item) {
                case ImagePlus imp -> bvv.showImagePlus(imp); // manages multiSources internally
                case ImgPlus<?> img -> bvv.showImgPlus(Collections.singletonList((ImgPlus) img)); // manages multiSources internally
                case RandomAccessibleInterval<?> rai -> {
                    // show(RAI, cal) doesn't manage multiSources or groups; handle both here
                    final BvvStackSource<?> src = (BvvStackSource<?>) bvv.show((RandomAccessibleInterval) rai, (double[]) null);
                    final int groupIdx = bvv.multiSources.size();
                    final int srcIdx = bvv.bvvHandle.getViewerPanel().state().getSources().size() - 1;
                    bvv.assignToNamedGroup("RAI " + (groupIdx + 1), groupIdx, srcIdx, 1,
                            bvv.bvvHandle.getViewerPanel());
                    bvv.multiSources.add(new BvvMultiSource(src));
                }
                case null -> throw new IllegalArgumentException("Null entries are not supported.");
                default -> throw new IllegalArgumentException("Unsupported type: " + item.getClass().getName());
            }
        }
        return bvv;
    }

    /**
     * Convenience factory: creates a BVV instance tethered to the given {@link SNT}
     * instance and immediately displays its currently loaded image data.
     * <p>
     * Equivalent to:
     * <pre>
     *   Bvv bvv = new Bvv(snt);
     *   bvv.showLoadedData();
     * </pre>
     * Typical Groovy/PySNT usage:
     * <pre>
     *   def bvv = Bvv.open(snt)
     *   bvv.add(snt.getPathAndFillManager().getTrees())
     * </pre>
     *
     * @param snt the {@link SNT} instance providing image data and paths
     * @return the fully initialised {@link Bvv} instance tethered to {@code snt}
     * @throws IllegalArgumentException if no valid image data is loaded in {@code snt}
     */
    public static Bvv open(final SNT snt) {
        final Bvv bvv = new Bvv(snt);
        bvv.showLoadedData();
        return bvv;
    }

    /**
     * Convenience factory: creates a standalone BVV viewer and displays a
     * {@link AbstractSpimData} dataset using BVV's pyramid-aware GPU cache manager.
     * Unlike the {@link ImgPlus}/{@link ImagePlus} paths, this does <em>not</em>
     * attempt to upload the entire volume at once: data is streamed as tiles on
     * demand, making it suitable for out-of-core datasets.
     * <p>
     * The caller is responsible for constructing the {@link AbstractSpimData}
     * object, typically via an XML/HDF5 loader:
     * </p>
     * <pre>
     *   import bdv.spimdata.XmlIoSpimDataMinimal
     *   spimData = new XmlIoSpimDataMinimal().load("/path/to/dataset.xml")
     *   def bvv = Bvv.open(spimData)
     * </pre>
     * or via Bio-Formats/IMS loaders that produce a {@link AbstractSpimData} with
     * a multiresolution pyramid.
     *
     * @param spimData the dataset to display
     * @return the fully initialised {@link Bvv} instance
     */
    public static Bvv open(final AbstractSpimData<?> spimData) {
        final Bvv bvv = new Bvv();
        bvv.show(spimData);
        return bvv;
    }

    /**
     * Convenience factory: opens a file path into a BVV viewer. See
     * {@link #open(String...)} for supported formats and behavior.
     *
     * @param filePathOrUrl the file path or URL to open
     * @return the fully initialised {@link Bvv} instance
     * @throws IllegalArgumentException if the file cannot be opened or an
     *                                  {@code .ims} directory is not writable
     */
    public static Bvv open(final String filePathOrUrl) {
        return open(new String[]{filePathOrUrl});
    }

    /**
     * Convenience factory: opens one or more file paths into the same BVV
     * viewer window, choosing the most appropriate loading strategy per file:
     * <ul>
     *   <li><b>.ims</b> Imaris HDF5: creates a BDV XML sidecar file next to
     *       the {@code .ims} file (using the same base name, e.g.
     *       {@code dataset.xml}), then loads it via {@link XmlIoSpimDataMinimal}.
     *       BVV's pyramid-aware GPU cache manager is used, so the full volume is
     *       never loaded into RAM. If the directory is not writable, an
     *       {@link IllegalArgumentException} is thrown with instructions to
     *       create the XML manually using
     *       {@code Plugins > BigDataViewer > Create XML for Imaris file}.</li>
     *   <li><b>.xml</b> BDV XML/HDF5: loaded directly via
     *       {@link XmlIoSpimDataMinimal} and displayed using BVV's cache
     *       manager. This covers BDV HDF5 and BDV N5 datasets.</li>
     *   <li><b>.n5 / .zarr</b> directories: opened directly via {@code
     *       n5-viewer_fiji} (no XML sidecar) and displayed using BVV's cache
     *       manager. This covers plain N5 multiscale groups and OME-NGFF
     *       (OME-Zarr) containers.</li>
     *   <li><b>anything else</b> delegated to {@link ImgUtils#open(String)}
     *       and displayed via the standard {@link ImgPlus} path. Very large
     *       flat volumes will fail with a descriptive error rather than a GL
     *       crash.</li>
     * </ul>
     * Typical Groovy/PySNT usage:
     * <pre>
     *   def bvv = Bvv.open("/path/to/reference.xml", "/path/to/moving.ims")
     * </pre>
     *
     * @param paths one or more file paths or URLs to open
     * @return the fully initialised {@link Bvv} instance
     * @throws IllegalArgumentException if any file cannot be opened or an
     *                                  {@code .ims} directory is not writable
     */
    public static Bvv open(final String... paths) {
        final Bvv bvv = new Bvv();
        for (final String path : paths) {
            final Object source = resolvePathToSource(path);
            if (source instanceof AbstractSpimData<?> sd) {
                bvv.show(sd, path);
            } else if (source instanceof BigDataUtils.N5Sources n5) {
                bvv.show(n5, path);
            } else {
                //noinspection unchecked,rawtypes
                bvv.show((ImgPlus) source);
            }
        }
        return bvv;
    }

    /**
     * Resolves a file path to either an {@link AbstractSpimData} (for
     * {@code .ims} and {@code .xml} files) or an {@link ImgPlus} (fallback).
     * Shared by {@link #open(String)} and {@link #open(String...)}.
     *
     * @see sc.fiji.snt.util.BigDataUtils#resolvePathToSource(String)
     */
    private static Object resolvePathToSource(final String filePathOrUrl) {
        return sc.fiji.snt.util.BigDataUtils.resolvePathToSource(filePathOrUrl);
    }

    /**
     * Opens a SpimData dataset and records its source file path (see {@link #show(AbstractSpimData)}).
     *
     * @param spimData   the dataset to display
     * @param sourcePath the path/URL from which spimData was loaded; ignored if null or blank
     * @return list containing a single {@link BvvMultiSource} grouping all setups
     */
    public List<BvvMultiSource> show(final AbstractSpimData<?> spimData, final String sourcePath) {
        registerDatasetPath(spimData, sourcePath);
        return show(spimData);
    }

    /**
     * Opens sources loaded from an N5/OME-Zarr container and records its path (see
     * {@link #show(BigDataUtils.N5Sources)}).
     *
     * @param n5Sources  the sources to display
     * @param sourcePath the path/URL of the container; ignored if null or blank
     * @return list containing a single {@link BvvMultiSource} grouping all setups
     */
    public List<BvvMultiSource> show(final BigDataUtils.N5Sources n5Sources, final String sourcePath) {
        registerDatasetPath(n5Sources, sourcePath);
        return show(n5Sources);
    }

    @Override
    protected void showDataset(final Object source, final String path) {
        final int visible = (bvvHandle == null) ? 0 : bvvHandle.getViewerPanel().state().getVisibleSources().size();
        final String problem = BvvUtils.samplerLimitProblem(visible, BigDataUtils.countSources(source));
        if (problem != null) throw new IllegalArgumentException(problem);
        if (source instanceof AbstractSpimData<?> sd) show(sd, path);
        else if (source instanceof BigDataUtils.N5Sources n5) show(n5, path);
        else throw new IllegalArgumentException("Not a streamable dataset: " + path);
    }

    /**
     * Displays a {@link AbstractSpimData} dataset using BVV's pyramid-aware GPU
     * cache manager. Each setup (channel/angle) is added as a source and wrapped
     * in a {@link BvvMultiSource}. Unlike the {@link ImgPlus}/{@link ImagePlus}
     * paths, the full volume is never loaded into RAM or GPU at once.
     *
     * @param spimData the dataset to display
     * @return list of {@link BvvMultiSource}, one per BDV setup, in setup order
     */
    public List<BvvMultiSource> show(final AbstractSpimData<?> spimData) {
        // Use addTo when a window already exists so all sources share the same viewer
        final BvvOptions opts = bvvHandle != null
                ? bvv.vistools.Bvv.options().addTo(bvvHandle) : options;
        final List<BvvStackSource<?>> sources = BvvFunctions.show(spimData, opts);
        if (sources.isEmpty()) return Collections.emptyList();

        // This AbstractSpimData path has no hook to force the pyramid-aware renderer the way
        // Bvv#show(BigDataUtils.N5Sources) does, since BvvFunctions.show(spimData, opts) builds its
        // own Source instances internally. Just log if a setup looks likely to hit BVV's blocking
        // single-texture path, so a slow first paint on a BDV-XML/HDF5/IMS dataset is not mysterious
        for (final BvvStackSource<?> s : sources) {
            for (final SourceAndConverter<?> sac : s.getSources()) {
                BvvUtils.warnIfLikelySimpleStack(sac.getSpimSource(), 0);
            }
        }

        // Populate dims/cal so the marker bounds check works for SpimData sources
        populateDimsAndCal(spimData);

        final String datasetName = deriveDatasetName(sources, spimData);

        // Attach control panel on first source of the first dataset
        if (bvvHandle == null) {
            bvvHandle = sources.getFirst().getBvvHandle();
            attachControlPanel(sources.getFirst());
        }

        final BvvMultiSource multi = registerMultiSource(sources, datasetName);

        addUnmixingCard(multi, datasetName, spimData);

        return Collections.singletonList(multi);
    }

    /**
     * Displays sources loaded from an N5 or OME-Zarr container (see {@link BigDataUtils#resolvePathToSource(String)}),
     * using BVV's pyramid-aware GPU cache manager. Unlike {@link #show(AbstractSpimData)}, there is no BDV-XML
     * descriptor or {@link AbstractSpimData} involved: sources are built directly using  {@code n5-viewer_fiji}.
     *
     * @param n5Sources the sources to display
     * @return list containing a single {@link BvvMultiSource} grouping all setups
     */
    public List<BvvMultiSource> show(final BigDataUtils.N5Sources n5Sources) {
        // Whether this Bvv instance had no window at all before this call, distinct from bvvHandle's state
        // *during* the loop below, which changes as soon as the first channel is shown. Needed so "attach
        // control panel" further down still fires exactly once/
        final boolean firstEverSource = bvvHandle == null;
        final List<BvvStackSource<?>> sources = new ArrayList<>();
        // Streamed pyramids need many more GPU tiles than plain images: if the tiles required for a full-screen view
        // do not fit, BVV evicts and re-requests them every frame (flicker). Only possible before the first window
        if (bvvHandle == null)
            options.maxCacheSizeInMB(BvvUtils.effectiveCacheMB(n5Sources.sources().size(), true));
        for (final SourceAndConverter<?> original : n5Sources.sources()) {
            // Views (e.g., one channel sliced out of a multichannel array) are not streamable by BVV
            final SourceAndConverter<?> soc = BvvUtils.ensureCellBacked(original, n5Sources.chunkShape(), n5Sources.remote());
            streamedSources.add(soc);
            // NB: Each channel is a separate BvvFunctions.show(...) call, and options *without* addTo(...) always
            // opens a brand new top-level window. Deciding "attach to existing handle" once, before any
            // channel exists, meant bvvHandle was still null for the whole loop on a fresh Bvv, so
            // every channel got its own window instead of being appended to the first one
            final BvvOptions opts = bvvHandle != null
                    ? bvv.vistools.Bvv.options().addTo(bvvHandle) : options;
            // Nudge BVV toward its pyramid-aware, block-streaming renderer instead of a single full-volume texture
            // upload, when the source structurally supports it
            BvvUtils.preferMultiResolutionIfSafe(soc.getSpimSource(), 0);
            final BvvStackSource<?> source = BvvFunctions.show(soc, n5Sources.numTimepoints(), opts);
            sources.add(source);
            if (bvvHandle == null) bvvHandle = source.getBvvHandle(); // subsequent channels attach to this window
        }
        if (sources.isEmpty()) return Collections.emptyList();

        // Let BVV advance our fetch queues on every new frame (drops requests for views no longer shown)
        BvvUtils.syncQueuesWithViewer(bvvHandle);
        startFrameProfiling();

        // Populate dims/cal from the first source's own metadata
        populateDimsAndCal(sources.getFirst());

        final String datasetName = deriveDatasetName(sources, n5Sources);

        // Attach control panel on first source of the first dataset. bvvHandle is already set by
        // the loop above, so this checks firstEverSource instead to still fire exactly once, the
        // very first time any source is shown
        if (firstEverSource) {
            attachControlPanel(sources.getFirst());
        }

        final BvvMultiSource multi = registerMultiSource(sources, datasetName);

        addUnmixingCard(multi, datasetName, n5Sources);

        return Collections.singletonList(multi);
    }


    /**
     * Displays the BVV viewer with the specified image.
     *
     * @param imp the ImagePlus to display
     * @return the BvvSource representing the displayed image
     * @throws IllegalArgumentException if the image type is unsupported (COLOR_256)
     */
    public BvvSource show(final ImagePlus imp) {
        return showImagePlus(imp);
    }

    private <T extends RealType<T>> BvvSource displayData(final boolean secondary) {
        if (snt == null)
            throw new IllegalArgumentException("This function is only available in snt-aware Bvv instances");
        if (!snt.accessToValidImageData()) throw new IllegalArgumentException("No valid image data available");

        if (secondary && secondaryLayerSource != null) {
            // Bvv.options().addTo() always adds a new source, it never replaces an existing one, so a
            // reload (e.g., after the secondary layer is flushed and re-loaded) would otherwise stack
            // a duplicate "Secondary layer" source on top of the stale one. Remove it first instead,
            // from both the viewer and multiSources' own bookkeeping (dataset numbering, transform
            // export, channel-unmixing cards all iterate that list)
            secondaryLayerSource.removeFromBvv();
            multiSources.remove(secondaryLayerSource);
            secondaryLayerSource = null;
        }
        RandomAccessibleInterval<T> data = (secondary) ? snt.getSecondaryData() : snt.getLoadedData();
        cal = new double[]{snt.getPixelWidth(), snt.getPixelHeight(), snt.getPixelDepth()};
        dims = new long[]{data.dimension(0), data.dimension(1), data.dimension(2)};
        final int maxVal = switch (data.getType().getBitsPerPixel()) {
            case 8 -> BvvUtils.MAX_UINT8;
            case 16 -> BvvUtils.MAX_UINT16;
            default -> BvvUtils.MAX_UINT16; // 32-bit float handled by toUnsignedShortIfFloat, others fallback to 16-bit range
        };
        final double[] minMax = new double[]{0, maxVal}; // safe defaults
        if (secondary && snt.getStatsSecondary().max > 0) {
            minMax[0] = snt.getStatsSecondary().min;
            minMax[1] = snt.getStatsSecondary().max;
        } else if (snt.getStats().max > 0) {
            minMax[0] = snt.getStats().min;
            minMax[1] = snt.getStats().max;
        }
        final String label = String.format("Tracing Data (%s): C%d, T%d",
                (secondary) ? "Secondary layer" : "Main image", snt.getChannel(), snt.getFrame());
        final String unit = snt.getSpacingUnits();
        calUnit = BoundingBox.sanitizedUnit(unit);
        final BvvOptions opt = (bvvHandle != null ? bvv.vistools.Bvv.options().addTo(bvvHandle) : options);
        @SuppressWarnings({"unchecked", "rawtypes"})
        final BvvStackSource<?> source = showCalibratedSource(
                (net.imglib2.RandomAccessibleInterval) ImgUtils.toUnsignedShortIfFloat(data, minMax[0], minMax[1]),
                label, cal, unit, opt);
        source.setDisplayRange(minMax[0], minMax[1]);
        if (bvvHandle == null) bvvHandle = source.getBvvHandle();
        attachControlPanel(source);
        final BvvMultiSource multi = new BvvMultiSource(source);
        multiSources.add(multi);
        if (secondary) secondaryLayerSource = multi;
        return source;
    }

    private BvvOptions configureBvvOptionsForImage(final ImagePlus imp) {
        return configureBvvOptionsForImage(imp.getNSlices(), imp.getNChannels());
    }

    private BvvOptions configureBvvOptionsForImage(final long nSlices, final int nChannels) {
        final int blockSize = nSlices <= 32 ? 32 : nSlices <= 64 ? 64 : 128;
        // Read render quality preferences (set via SNT's Preferences)
        final BvvUtils.RenderQuality quality = BvvUtils.getRenderQuality();
        final int renderW = quality.size;
        final int renderH = quality.size;
        final int maxMillis = quality.millis;
        final double maxStep = SNTPrefs.getBvvMaxStep();
        final int cacheMB = BvvUtils.effectiveCacheMB(nChannels, false);
        SNTUtils.log(String.format(
                "BVV: %d slices, %d ch, blockSize=%d renderRes=%dx%d maxMillis=%d maxStep=%.1f cache=%dMB",
                nSlices, nChannels, blockSize, renderW, renderH, maxMillis, maxStep, cacheMB));
        return BvvUtils.applyRenderQuality(bvv.vistools.Bvv.options()
                .preferredSize(BvvUtils.DEFAULT_WINDOW_SIZE, BvvUtils.DEFAULT_WINDOW_SIZE)
                .frameTitle("SNT BVV")
                .maxCacheSizeInMB(cacheMB)
                .cacheBlockSize(blockSize)
                .maxAllowedStepInVoxels(maxStep));
    }


    @SuppressWarnings("UnusedReturnValue")
    private BvvSource showImagePlus(final ImagePlus imp) {
        if (imp.getNSlices() <= 1) {
            throw new IllegalArgumentException(
                    "BVV requires 3D volumetric data but '" + imp.getTitle() + "' is a 2D image.");
        }
        // ImageJFunctions.wrap* produces dims [W, H, C, Z, T] for hyperstacks,
        // but AxisOrder constants assume [X, Y, Z, C, T]. For multichannel images
        // this mismatch causes BVV to treat Z-slices as channels (60 sources → 61 samplers).
        // Fix: extract each channel as an independent 3D XYZ source.
        if (imp.getNChannels() > 1) {
            final BvvMultiSource multi = showImagePlusMultiChannel(imp);
            return multi.getLeader(); // return BvvSource for callers that just need a handle
            // multi is already stored in multiSources by showImagePlusMultiChannel
        }
        // Single channel: simple 3D or 4D wrap
        if (ImagePlus.GRAY32 == imp.getType())
            ImpUtils.convertTo16bit(imp);
        cal = new double[]{imp.getCalibration().pixelWidth, imp.getCalibration().pixelHeight, imp.getCalibration().pixelDepth};
        dims = new long[]{imp.getWidth(), imp.getHeight(), imp.getNSlices()};
        final String unit = imp.getCalibration().getUnit();
        calUnit = BoundingBox.sanitizedUnit(unit);
        final BvvOptions opt = configureBvvOptionsForImage(imp).axisOrder(BvvUtils.getAxisOrder(imp));
        final net.imglib2.RandomAccessibleInterval<?> wrappedImp = switch (imp.getType()) {
            case ImagePlus.COLOR_256 -> throw new IllegalArgumentException("Unsupported image type (COLOR_256).");
            case ImagePlus.GRAY8 -> ImageJFunctions.wrapByte(imp);
            case ImagePlus.GRAY16 -> ImageJFunctions.wrapShort(imp);
            default -> ImageJFunctions.wrapRGBA(imp);
        };
        @SuppressWarnings({"unchecked", "rawtypes"})
        final BvvStackSource<?> source = showCalibratedSource(
                (net.imglib2.RandomAccessibleInterval) wrappedImp, imp.getTitle(), cal, unit, imp.getNFrames(), opt);
        applyLuts(imp, source);
        if (bvvHandle == null) bvvHandle = source.getBvvHandle();
        final BigVolumeViewer bvv = ((BvvHandleFrame) bvvHandle).getBigVolumeViewer();
        // initTransform must use canvas dimensions (not frame dimensions which include the card panel)
        SwingUtilities.invokeLater(() -> {
            final int cw = bvv.getViewer().getDisplay().getWidth();
            final int ch = bvv.getViewer().getDisplay().getHeight();
            InitializeViewerState.initTransform(cw > 0 ? cw : 512, ch > 0 ? ch : 512,
                    false, bvv.getViewer().state());
        });
        // Compute and apply image-derived camera params
        final double[] cam = computeCamParams(imp);
        bvvHandle.getViewerPanel().setCamParams(cam[0], cam[1], cam[2]);
        // Sync overlayRenderer fields before attachControlPanel so CameraControls
        // reads correct initial values (not the hardwired 2000/1000/1000)
        if (pathOverlay != null) {
            pathOverlay.overlayRenderer.dCam = cam[0];
            pathOverlay.overlayRenderer.nearClip = cam[1];
            pathOverlay.overlayRenderer.farClip = cam[2];
        }
        attachControlPanel(source);
        // Sync annotation overlay (created inside attachControlPanel) with image-derived params
        if (annotationOverlay != null)
            annotationOverlay.setCamParams(cam[0], cam[1], cam[2]);
        if (tracer != null && tracer.tracingOverlay != null)
            tracer.tracingOverlay.setCamParams(cam[0], cam[1], cam[2]);
        // Wrap single-channel source as BvvMultiSource so show(List) can track it uniformly
        final int groupIdx = multiSources.size();
        final int srcIdx = bvvHandle.getViewerPanel().state().getSources().size() - 1;
        assignToNamedGroup(imp.getTitle(), groupIdx, srcIdx, 1, bvvHandle.getViewerPanel());
        final BvvMultiSource multi = new BvvMultiSource(source);
        multiSources.add(multi);
        return source;
    }

    private BvvMultiSource showImagePlusMultiChannel(final ImagePlus imp) {
        // Extract each channel as a separate 3D XYZ source to avoid AxisOrder
        // mismatch between ImageJFunctions' [W,H,C,Z,T] layout and BVV's [X,Y,Z,C] expectation
        cal = new double[]{imp.getCalibration().pixelWidth, imp.getCalibration().pixelHeight, imp.getCalibration().pixelDepth};
        dims = new long[]{imp.getWidth(), imp.getHeight(), imp.getNSlices()};
        final String unit = imp.getCalibration().getUnit();
        calUnit = BoundingBox.sanitizedUnit(unit);
        // Each channelImp has nChannels=1; derive axis order from Z and T only
        final AxisOrder channelAxisOrder = imp.getNSlices() == 1 && imp.getNFrames() == 1 ? AxisOrder.XY
                : imp.getNSlices() > 1 && imp.getNFrames() > 1 ? AxisOrder.XYZT
                  : imp.getNSlices() > 1 ? AxisOrder.XYZ
                    : AxisOrder.XYT;
        // No sourceTransform in opts, calibration is baked into each CalibratedSource
        final BvvOptions baseOpt = configureBvvOptionsForImage(imp)
                .axisOrder(channelAxisOrder);
        // Determine once whether we're adding to an existing window
        final boolean hasExistingWindow = bvvHandle != null;
        BvvStackSource<?> leaderSource = null;
        final List<BvvStackSource<?>> followerSources = new ArrayList<>();
        for (int c = 1; c <= imp.getNChannels(); c++) {
            final ImagePlus channelImp = ImpUtils.getChannel(imp, c);
            if (ImagePlus.GRAY32 == channelImp.getType()) ImpUtils.convertTo16bit(channelImp);
            final String title = imp.getTitle() + " (Ch" + c + ")";
            final BvvOptions chOpt = (!hasExistingWindow && leaderSource == null)
                    ? baseOpt
                    : baseOpt.addTo(bvvHandle != null ? bvvHandle : leaderSource.getBvvHandle());
            // Wrap as a RAI and use showCalibratedSource so unit propagates to scale bar
            final net.imglib2.RandomAccessibleInterval<?> wrappedRai = switch (channelImp.getType()) {
                case ImagePlus.GRAY8 -> ImageJFunctions.wrapByte(channelImp);
                case ImagePlus.GRAY16 -> ImageJFunctions.wrapShort(channelImp);
                default -> ImageJFunctions.wrapRGBA(channelImp);
            };
            @SuppressWarnings({"unchecked", "rawtypes"})
            final BvvStackSource<?> chSource = showCalibratedSource(
                    (net.imglib2.RandomAccessibleInterval) wrappedRai, title, cal, unit, imp.getNFrames(), chOpt);
            if (leaderSource == null) {
                leaderSource = chSource;
                if (!hasExistingWindow) {
                    bvvHandle = chSource.getBvvHandle();
                    final BigVolumeViewer bvv2 = ((BvvHandleFrame) bvvHandle).getBigVolumeViewer();
                    SwingUtilities.invokeLater(() ->
                            InitializeViewerState.initTransform(
                                    bvv2.getViewerFrame().getWidth(),
                                    bvv2.getViewerFrame().getHeight(),
                                    false, bvv2.getViewer().state()));
                    final double[] cam = computeCamParams(imp);
                    applyInitialCamParams(chSource, cam);
                }
            } else {
                followerSources.add(chSource);
            }
            // Apply LUT for this channel
            if (imp.getLuts().length >= c) {
                final int rgb = imp.getLuts()[c - 1].getRGB(255);
                chSource.getConverterSetups().getFirst().setColor(new ARGBType(rgb));
                chSource.getConverterSetups().getFirst().setDisplayRange(
                        imp.getLuts()[c - 1].min, imp.getLuts()[c - 1].max);
            }
        }
        // Group assignment must happen synchronously here: source count is correct
        // immediately after the channel loop, before any other sources are added
        final int groupIdx = multiSources.size();
        final int startIdx = bvvHandle.getViewerPanel().state().getSources().size() - (followerSources.size() + 1);
        assignToNamedGroup(imp.getTitle(), groupIdx, startIdx, followerSources.size() + 1,
                bvvHandle.getViewerPanel());
        final BvvMultiSource multi = new BvvMultiSource(leaderSource, followerSources);
        multiSources.add(multi);
        addUnmixingCard(multi, imp.getTitle(), null);
        return multi;
    }

    /**
     * Adds a channel unmixing card for multichannel (2+) sources, keeping the Scene Controls and
     * SNT Controls cards after it. No-op for single-channel sources or if the viewer is not available.
     */
    private void addUnmixingCard(final BvvMultiSource multi, final String name, final Object dataset) {
        if (multi.size() < 2 || currentBvv == null) return;
        final String mixerTitle = unmixingCard.uniqueTitle(name);
        SwingUtilities.invokeLater(() -> {
            final bdv.ui.CardPanel cp = currentBvv.getViewerFrame().getCardPanel();
            final JPanel mixPanel = unmixingPanel(multi, dataset);
            cp.addCard(mixerTitle, mixPanel, false);
            resizeCardPanelsAsNeeded(sceneControlsCard, mixPanel); // the unmixing card may be the widest
            // Reorder: move Scene Controls and SNT Annotations after the unmixing card
            if (sceneControlsCard != null) {
                cp.removeCard("Scene Controls");
                cp.addCard("Scene Controls", sceneControlsCard, true);
            }
            if (sntAnnotationsCard != null) {
                cp.removeCard("SNT Controls");
                cp.addCard("SNT Controls", sntAnnotationsCard, true);
            }
            readdResolutionLevelsCard(cp);
        });
    }

    /**
     * Applies camera parameters to the viewer and to the overlays, and attaches the control panel
     * (to be called once, when the first source of a new window is shown).
     */
    private void applyInitialCamParams(final BvvStackSource<?> source, final double[] cam) {
        bvvHandle.getViewerPanel().setCamParams(cam[0], cam[1], cam[2]);
        if (pathOverlay != null) {
            pathOverlay.overlayRenderer.dCam = cam[0];
            pathOverlay.overlayRenderer.nearClip = cam[1];
            pathOverlay.overlayRenderer.farClip = cam[2];
        }
        attachControlPanel(source);
        if (annotationOverlay != null)
            annotationOverlay.setCamParams(cam[0], cam[1], cam[2]);
        if (tracer != null && tracer.tracingOverlay != null)
            tracer.tracingOverlay.setCamParams(cam[0], cam[1], cam[2]);
    }

    /** Groups the sources of a single dataset into a named group and registers them as one BvvMultiSource. */
    private BvvMultiSource registerMultiSource(final List<BvvStackSource<?>> sources, final String datasetName) {
        final BvvStackSource<?> leaderSource = sources.getFirst();
        final List<BvvStackSource<?>> followerSources = new ArrayList<>(sources.subList(1, sources.size()));
        final int groupIdx = multiSources.size();
        final int startIdx = bvvHandle.getViewerPanel().state().getSources().size() - sources.size();
        assignToNamedGroup(datasetName, groupIdx, startIdx, sources.size(), bvvHandle.getViewerPanel());
        final BvvMultiSource multi = new BvvMultiSource(leaderSource, followerSources);
        multiSources.add(multi);
        return multi;
    }

    /** Populates dims/cal from the first setup's metadata (no-op if already set). */
    private void populateDimsAndCal(final AbstractSpimData<?> spimData) {
        if (dims != null && cal != null) return;
        try {
            final var setups = spimData.getSequenceDescription().getViewSetupsOrdered();
            if (!setups.isEmpty()) {
                final var setup = setups.getFirst();
                if (setup.hasSize()) {
                    final var sz = setup.getSize();
                    dims = new long[]{sz.dimension(0), sz.dimension(1), sz.dimension(2)};
                }
                if (setup.hasVoxelSize()) {
                    final var vs = setup.getVoxelSize();
                    cal = new double[]{vs.dimension(0), vs.dimension(1), vs.dimension(2)};
                    calUnit = (vs.unit() != null && !vs.unit().isBlank())
                            ? BoundingBox.sanitizedUnit(vs.unit()) : "pixel";
                }
            }
        } catch (final Exception ignored) {} // defensive: never break rendering for a metadata hiccup
    }

    /** Populates dims/cal from the source's own metadata (no-op if already set). */
    private void populateDimsAndCal(final BvvStackSource<?> firstSource) {
        if (dims != null && cal != null) return;
        try {
            final var src = firstSource.getSources().getFirst().getSpimSource();
            final var itvl = src.getSource(0, 0);
            dims = new long[]{itvl.dimension(0), itvl.dimension(1), itvl.dimension(2)};
            final var vd = src.getVoxelDimensions();
            if (vd != null) {
                cal = new double[]{vd.dimension(0), vd.dimension(1), vd.dimension(2)};
                calUnit = (vd.unit() != null && !vd.unit().isBlank())
                        ? BoundingBox.sanitizedUnit(vd.unit()) : "pixel";
            }
        } catch (final Exception ignored) {} // defensive: never break rendering for a metadata hiccup
    }

    /**
     * Derives a display name matching the Sources card: the first source's name without its channel
     * suffix, falling back to the dataset's file/folder name and then to a generic label.
     */
    private String deriveDatasetName(final List<BvvStackSource<?>> sources, final AbstractSpimData<?> spimData) {
        String datasetName = null;
        try {
            if (!sources.isEmpty()) {
                final var sacs = sources.getFirst().getSources();
                if (sacs != null && !sacs.isEmpty()) {
                    datasetName = sacs.getFirst().getSpimSource().getName();
                    datasetName = datasetName.replaceAll("\\s*\\(Ch\\d+\\)$", "");
                }
            }
        } catch (final Exception ignored) {}
        if (datasetName == null || datasetName.isBlank()) {
            try {
                if (spimData.getBasePathURI() != null) {
                    datasetName = new File(spimData.getBasePathURI()).getName();
                    final int dot = datasetName.lastIndexOf('.');
                    if (dot > 0)
                        datasetName = datasetName.substring(0, dot);
                }
            } catch (final Exception ignored) {}
        }
        if (datasetName == null || datasetName.isBlank())
            datasetName = "Dataset " + (multiSources.size() + 1);
        return datasetName;
    }

    /** Derives a display name for N5/OME-Zarr sources, stripping any per-channel suffix. */
    private String deriveDatasetName(final List<BvvStackSource<?>> sources, final BigDataUtils.N5Sources n5Sources) {
        String datasetName = n5Sources.name();
        try {
            final String firstName = sources.getFirst().getSources().getFirst().getSpimSource().getName();
            if (firstName != null && !firstName.isBlank())
                datasetName = firstName.replaceAll("_ch\\d+$", "");
        } catch (final Exception ignored) {}
        if (datasetName == null || datasetName.isBlank())
            datasetName = "Dataset " + (multiSources.size() + 1);
        return datasetName;
    }

    /**
     * Searches for the strongest peak along the ray: tight window first, widening to the full ray extent only
     * if nothing significant is found.
     */
    private double[] searchPeakWithFallbacks(final java.util.Collection<bdv.viewer.SourceAndConverter<?>> toSample,
                                             final int tp, final double focalT, final double[][] ray,
                                             final VolumeViewerPanel vp, final double near, final double far,
                                             final long budgetNanos) {
        // Tight radius first (keeps the result tethered to the clicked point, see  BvvUtils#RAY_SEARCH_RADIUS_VOXELS);
        // only widen if that finds nothing significant, so a click that's merely a few voxels off a thin/dim structure
        // doesn't silently come back empty. "Significant" (see PEAK_SIGNIFICANCE) matters as much as "found": a window
        // can contain some nonzero sample (background/noise, a few % of the display range) without containing the
        // actually-visible structure the user clicked on, which may sit outside the window entirely
        final boolean unbounded = budgetNanos == BvvUtils.NO_DEADLINE;
        final long startNanos = System.nanoTime();
        final long deadline = unbounded ? BvvUtils.NO_DEADLINE : startNanos + budgetNanos;
        final long hardDeadline = unbounded ? BvvUtils.NO_DEADLINE : startNanos + PICK_HARD_CAP_NANOS;
        long tp0 = BvvProfiler.start();
        double[] result = searchPeakAcrossSources(toSample, tp, focalT, ray, vp, near, far, BvvUtils.RAY_SEARCH_RADIUS_VOXELS, hardDeadline);
        BvvProfiler.stop("rayMaxima pass 1 (tight)", tp0);
        if ((result == null || result[3] < PEAK_SIGNIFICANCE) && !BvvUtils.pastDeadline(deadline)) {
            tp0 = BvvProfiler.start();
            final double[] wide = searchPeakAcrossSources(toSample, tp, focalT, ray, vp, near, far, BvvUtils.RAY_SEARCH_RADIUS_VOXELS_WIDE, hardDeadline);
            BvvProfiler.stop("rayMaxima pass 2 (wide)", tp0);
            if (wide != null && (result == null || wide[3] > result[3])) {
                result = wide;
            }
        }
        if (result == null || result[3] < PEAK_SIGNIFICANCE) {
            // Neither window found a peak clearly above background: the visible structure is not near the view's
            // current focal plane at all (common right after loading a dataset, or after navigating without scrolling
            // depth to match). Fall back to searching the ray's entire near-to-far extent rather than settling for a
            // dim/background sample or perpetually returning the (likely wrong) focal-plane position
            tp0 = BvvProfiler.start();
            final long graceEnd = System.nanoTime() + PICK_FULL_RAY_GRACE_NANOS;
            final long fullDeadline = unbounded ? BvvUtils.NO_DEADLINE
                    : ((hardDeadline - graceEnd > 0) ? hardDeadline : graceEnd);
            final double[] full = searchPeakAcrossSources(toSample, tp, focalT, ray, vp, near, far, BvvUtils.RAY_SEARCH_RADIUS_VOXELS_FULL, fullDeadline);
            BvvProfiler.stop("rayMaxima pass 3 (full ray)", tp0);
            if (full != null && (result == null || full[3] > result[3])) {
                result = full;
            }
        }
        if (BvvUtils.pastDeadline(hardDeadline))
            SNTUtils.log("BVV: pick hit its " + (PICK_HARD_CAP_NANOS / 1_000_000) + " ms hard cap; result may be partial");
        return result;
    }

    /**
     * Creates a named group in the viewer containing all channels of one image,
     * replacing the auto-generated "group N" label. Uses the modern
     * {@link bdv.viewer.SynchronizedViewerState} API.
     * <p>
     * BVV pre-allocates groups at construction time (one per source group). If a
     * group already exists at {@code groupIdx} we reuse and rename it; otherwise
     * we add a new one.
     * </p>
     */
    private void assignToNamedGroup(final String name,
                                    final int groupIdx,
                                    final int startIdx,
                                    final int numChannels,
                                    final VolumeViewerPanel viewerPanel) {
        if (viewerPanel == null) return;
        try {
            final bdv.viewer.SynchronizedViewerState state = viewerPanel.state();
            final List<bdv.viewer.SourceGroup> groups = state.getGroups();
            final bdv.viewer.SourceGroup handle;
            if (groupIdx < groups.size()) {
                // Reuse the pre-allocated group: clear its existing auto-assignments first
                handle = groups.get(groupIdx);
                state.removeSourcesFromGroup(new ArrayList<>(state.getSourcesInGroup(handle)), handle);
            } else {
                handle = new bdv.viewer.SourceGroup();
                state.addGroup(handle);
            }
            state.setGroupName(handle, name);
            state.setGroupActive(handle, true);
            final List<? extends bdv.viewer.SourceAndConverter<?>> allSources = state.getSources();
            final int endIdx = startIdx + numChannels - 1;
            for (int i = startIdx; i <= endIdx && i < allSources.size(); i++)
                state.addSourceToGroup(allSources.get(i), handle);
            SNTUtils.log("BVV group [" + groupIdx + "] '" + name + "': sources " + startIdx + "-" + endIdx);
        } catch (final Exception ex) {
            SNTUtils.log("BVV group assignment failed: " + ex.getMessage());
        }
        viewerPanel.requestRepaint();
    }

    private void applyLuts(final ImagePlus imp, final BvvStackSource<?> source) {
        if (imp.getLuts().length == imp.getNChannels()) {
            for (int i = 0; i < imp.getNChannels(); i++) {
                source.getConverterSetups().get(i).setColor(new ARGBType(imp.getLuts()[i].getRGB(255)));
                source.getConverterSetups().get(i).setDisplayRange(imp.getLuts()[i].min, imp.getLuts()[i].max);
            }
        }
    }

    private void attachControlPanel(final BvvSource source) {
        // addCard() calls below build JComponents directly, which is unsafe off-EDT
        // (e.g. called from a SciJava command thread): see Bdv#initializeCardPanel
        // for the matching CardPanel-vs-AWT-tree-lock deadlock this avoids
        if (!SwingUtilities.isEventDispatchThread()) {
            try {
                SwingUtilities.invokeAndWait(() -> attachControlPanel(source));
            } catch (final Exception e) {
                SNTUtils.log("BVV: failed to attach control panel on EDT (" + e.getMessage() + ")");
            }
            return;
        }
        final BigVolumeViewer bvv = ((BvvHandleFrame) source.getBvvHandle()).getBigVolumeViewer();
        if (currentBvv != bvv) { // Initialize overlay and add cards only once per viewer instance
            currentBvv = bvv;
            initializePathOverlay(currentBvv);
            initializeAnnotationOverlay(currentBvv);
            registerRecenterListener(currentBvv);
            if (snt != null) {
                tracer = new Tracer(snt);
                registerActiveSourceListener(currentBvv.getViewer().state());
                installContextMenu();
                // We'll re-assign the viewer to the GUI here because only at this point the viewer frame is
                // available and this allows snt.getUI().setBvv() to inject the window listener that monitors
                // window closing. Innocuous if viewer has been already assigned
                if (snt.getUI() != null) snt.getUI().setBvv(this);
            }
            sceneOverlay = new SceneOverlay();
            currentBvv.getViewer().getDisplay().overlays().add(sceneOverlay);
            pathOverlay.updatePaths();
            // Flush any markers added while annotations() was returning null (viewer not live yet)
            if (hasMarkerManager()) getMarkerManager().resyncOverlay();
            final VolumeViewerFrame bvvFrame = bvv.getViewerFrame();
            // Release resources when the window goes away. NB: SNTUI replaces the frame's window listeners when
            // tethered to this viewer, and calls dispose() itself
            bvvFrame.addWindowListener(new java.awt.event.WindowAdapter() {
                @Override
                public void windowClosed(final java.awt.event.WindowEvent e) {
                    dispose();
                }
            });
            final BvvActions actions = new BvvActions(bvv);
            // Transforms toolbar: added first so it appears just below the Groups card, collapsed by default
            bvvFrame.getCardPanel().addCard("Source Transforms", sourceTransformsToolbar(actions), false);
            // Scene controls
            sceneControlsCard =
                    new CameraControls(this, pathOverlay.overlayRenderer).getToolbar(actions);
            bvvFrame.getCardPanel().addCard("Scene Controls", sceneControlsCard, true);
            // SNT toolbar
            sntAnnotationsCard = sntToolbar(actions);
            bvvFrame.getCardPanel().addCard("SNT Controls", sntAnnotationsCard, true);
            addResolutionLevelsCard(bvvFrame.getCardPanel(), actions);
            initProgressBar(bvvFrame.getCardPanel());
            installFileDrop(bvvFrame.getCardPanel());
            // Register shortcuts through BDV's keybindings system so they are
            // handled at the same level as BVV's own shortcuts (e.g., Shift+B).
            // Using Swing's InputMap/ActionMap directly gets shadowed by BDV's
            // input trigger layer.
            final InputMap sntIMap = new InputMap();
            final ActionMap sntAMap = new ActionMap();
            registerSntKeybindings(sntIMap, sntAMap, actions, actions.addMarkerAction(), tracer);
            sntIMap.put(KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_S,
                    java.awt.event.InputEvent.SHIFT_DOWN_MASK), "snt-bvv-snapshot");
            sntAMap.put("snt-bvv-snapshot", snapshotAction());
            registerKeyframeCapture(sntIMap, sntAMap);
            // Command palette shortcut: wired unconditionally (not just in Stream mode), since the BVV
            // window can be opened in classic mode too, and its own keybindings layer needs this regardless
            if (snt != null && snt.getUI() != null) {
                registerCommandFinderAccelerator(sntIMap, sntAMap, snt.getUI().getCommandFinder());
            }
            bvvFrame.getKeybindings().addInputMap("snt", sntIMap);
            bvvFrame.getKeybindings().addActionMap("snt", sntAMap);
            // Surface BVV's own native commands in the command palette. Stream mode only: in classic
            // mode the palette already reaches this viewer through SNTUI's regular scraped menus/toolbars
            if (snt != null && snt.isStreamMode() && snt.getUI() != null) {
                registerNativeCommands(snt.getUI().getCommandFinder(),
                        bvvFrame.getKeybindings().getConcatenatedActionMap(),
                        bvvFrame.getKeybindings().getConcatenatedInputMap(),
                        List.of("SNT Stream (BVV)"),
                        new FlatSVGIcon("gui/bdv-logo-light.svg", IconFactory.defaultSize(), IconFactory.defaultSize()),
                        NATIVE_NAMES_EXCLUDED_FROM_PALETTE,
                        NATIVE_KEYS_EXCLUDED_FROM_PALETTE);

                // Add callouts for the on-boarding tour
                CalloutManager.add(sceneControlsCard, CalloutManager.AUTO,
                        "This toolbar allows for quick scene adjustments.", CalloutManager.groupFor(snt), CalloutManager.size() + 1);
                CalloutManager.add(sntAnnotationsCard, CalloutManager.AUTO,
                        "This toolbar controls tracing operations<br>and rendering of annotations.", CalloutManager.groupFor(snt), CalloutManager.size() + 1);
            }
            SwingUtilities.invokeLater(bvv::expandAndFocusCardPanel);
            resizeCardPanelsAsNeeded(sceneControlsCard);
            collapseGroupsCard(bvvFrame.getCardPanel());
        }
        // Initialize brightness from data percentiles (BVV doesn't do this automatically)
        initBrightnessOrRestore(bvv.getViewer().state(), bvv.getViewer().getConverterSetups(), null, null, "BVV");
    }

    /**
     * Computes appropriate camera parameters from image physical dimensions.
     * BVV camera params are in units of screen pixels; after initTransform
     * the image is scaled so its largest XY dimension fills the viewport,
     * so we derive depth extent in that space.
     *
     * @param imp the image being displayed
     * @return double[] {dCam, dClipNear, dClipFar}
     */
    double[] computeCamParams(final ImagePlus imp) {
        if (imp == null) return new double[]{BvvUtils.DEFAULT_D_CAM, BvvUtils.DEFAULT_NEAR_CLIP, BvvUtils.DEFAULT_FAR_CLIP};
        final double pw = (cal != null && cal[0] > 0) ? cal[0] : imp.getCalibration().pixelWidth;
        final double ph = (cal != null && cal[1] > 0) ? cal[1] : imp.getCalibration().pixelHeight;
        final double pd = (cal != null && cal[2] > 0) ? cal[2] : imp.getCalibration().pixelDepth;
        final int vpWidth = (bvvHandle != null) ? bvvHandle.getViewerPanel().getWidth() : 0;
        return BvvUtils.computeCamParams(pw, ph, pd, imp.getNSlices(), Math.max(imp.getWidth(), imp.getHeight()), vpWidth);
    }

    /**
     * Builds a {@link sc.fiji.snt.util.BigDataUtils.CalibratedSource} from a RAI,
     * calibration, unit, and name, then calls
     * {@link BvvFunctions#show(bdv.viewer.Source, int, BvvOptions)} so the unit
     * propagates to the scale bar renderer. The {@code opts} passed in must NOT
     * contain a {@code sourceTransform}, as calibration is already baked into the
     * source.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <T extends net.imglib2.type.numeric.RealType<T>> BvvStackSource<?> showCalibratedSource(
            final net.imglib2.RandomAccessibleInterval<T> rai,
            final String name,
            final double[] cal,
            final String unit,
            final BvvOptions opts) {
        final net.imglib2.realtransform.AffineTransform3D t = new net.imglib2.realtransform.AffineTransform3D();
        t.set(cal[0], 0, 0);
        t.set(cal[1], 1, 1);
        t.set(cal[2], 2, 2);
        final sc.fiji.snt.util.BigDataUtils.CalibratedSource<T> src =
                new sc.fiji.snt.util.BigDataUtils.CalibratedSource<>(rai, rai.getType(), t, name, cal, unit);
        return BvvFunctions.show((bdv.viewer.Source) src, 1, opts);
    }

    /**
     * Overload for timelapse data. {@code numTimepoints} sets the BVV time slider range.
     * The T axis is assumed to be the last dimension of {@code rai} (as produced by
     * {@code ImageJFunctions.wrapShort} on a single-channel hyperstack): the
     * {@link sc.fiji.snt.util.BigDataUtils.CalibratedSource} will slice along
     * {@code rai.numDimensions()-1} to return the correct frame for each timepoint.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <T extends net.imglib2.type.numeric.RealType<T>> BvvStackSource<?> showCalibratedSource(
            final net.imglib2.RandomAccessibleInterval<T> rai,
            final String name,
            final double[] cal,
            final String unit,
            final int numTimepoints,
            final BvvOptions opts) {
        final net.imglib2.realtransform.AffineTransform3D t = new net.imglib2.realtransform.AffineTransform3D();
        t.set(cal[0], 0, 0);
        t.set(cal[1], 1, 1);
        t.set(cal[2], 2, 2);
        // T is the outermost (last) dimension produced by ImageJFunctions.wrap for a
        // single-channel hyperstack [X, Y, Z, T]. timeDim=-1 for static volumes.
        final int timeDim = numTimepoints > 1 ? rai.numDimensions() - 1 : -1;
        final sc.fiji.snt.util.BigDataUtils.CalibratedSource<T> src =
                new sc.fiji.snt.util.BigDataUtils.CalibratedSource<>(rai, rai.getType(), t, name, cal, unit, timeDim);
        return BvvFunctions.show((bdv.viewer.Source) src, Math.max(1, numTimepoints), opts);
    }


    /**
     * Returns an {@link Action} that captures the current scene and saves it as
     * a timestamped PNG to {@code ~/Desktop/SNTsnapshots/}.
     * Runs the capture off the EDT via a {@link javax.swing.SwingWorker} so that
     * the render latch in {@link #screenshotImp()} can complete correctly.
     */
    private Action snapshotAction() {
        return new AbstractAction("BVV Snapshot") {
            @Override
            public void actionPerformed(final ActionEvent e) {
                new SwingWorker<ImagePlus, Void>() {
                    @Override
                    protected ImagePlus doInBackground() {
                        return snapshot("current");
                    }

                    @Override
                    protected void done() {
                        try {
                            final ImagePlus imp = get();
                            if (imp == null) {
                                SNTUtils.log("BVV snapshot: capture returned null");
                                return;
                            }
                            // Save to ~/Desktop/SNTsnapshots/
                            final java.io.File out = getSnapshotFile(null);
                            ImpUtils.save(imp, out.getAbsolutePath());
                            SNTUtils.log("BVV snapshot saved: " + out.getAbsolutePath());
                            if (currentBvv != null)
                                currentBvv.getViewer().showMessage("Snapshot saved: " + out.getName());
                        } catch (final Exception ex) {
                            SNTUtils.log("BVV snapshot error: " + ex.getMessage());
                        }
                    }
                }.execute();
            }
        };
    }

    /**
     * Registers a mouse listener that centers the view on the clicked point.
     * Finds the intensity peak along the click ray (or falls back to the
     * focal-plane intersection) and translates the viewer transform so that
     * world point maps to the screen center at viewerZ = 0 (the focal plane).
     * This forces BVV to load tiles at the clicked location, making subsequent
     * findClickRayMaxima() calls accurate.
     * <p>
     * Two gestures trigger it. While tracing, a single left-click recenters, as
     * dictated by {@link AbstractBigViewer.RecenterStrategy}
     * ({@code renderingOptions.strategy}). Otherwise, a plain left double-click
     * always recenters, regardless of strategy. While tracing, a double-click
     * finishes the path (see Tracer#handleClick).
     * <p>
     * On data still streaming from disk/network the animated recenter may race
     * against tile loading: the very next tracing click can land mid-animation,
     * against tiles that are still catching up to the previous recenter.
     */
    private void registerRecenterListener(final BigVolumeViewer bvv) {
        bvv.getViewer().getDisplay().getComponent().addMouseListener(
                new java.awt.event.MouseAdapter() {
                    // AWT only synthesizes mouseClicked with zero pixel movement between press and
                    // release; trackpad jitter (macOS especially) routinely suppresses it entirely.
                    // Detect clicks from press+release with a small tolerance instead (see Tracer's
                    // identical fix, which shares the same CLICK_MOVE_TOLERANCE_PX rationale).
                    private Point pressPoint;

                    @Override
                    public void mousePressed(final java.awt.event.MouseEvent e) {
                        pressPoint = e.getPoint();
                    }

                    @Override
                    public void mouseReleased(final java.awt.event.MouseEvent e) {
                        final Point start = pressPoint;
                        pressPoint = null;
                        if (start == null) return;
                        if (start.distance(e.getPoint()) > CLICK_MOVE_TOLERANCE_PX) return; // a real drag
                        handleClick(e);
                    }

                    private void handleClick(final java.awt.event.MouseEvent e) {
                        // Tracing enabled: react to single left-clicks
                        // Tracing disabled: Only react to plain left double-clicks;
                        // Always ignore modifiers and right/middle buttons so BVV's own drag/rotate interactions are unaffected
                        if (e.getButton() != java.awt.event.MouseEvent.BUTTON1) {
                            return;
                        }
                        final boolean reactTracingEnabled = tracingEnabled && e.getClickCount() == 1;
                        final boolean reactTracingDisabled = !tracingEnabled && e.getClickCount() == 2 && e.getModifiersEx() == 0;
                        if (!reactTracingEnabled && !reactTracingDisabled) {
                            return;
                        }
                        if (reactTracingEnabled && renderingOptions.strategy == RecenterStrategy.NEVER) {
                            return;
                        }

                        final VolumeViewerPanel vp = getViewerPanel();
                        if (vp == null) return;

                        // Find the world point to center on.
                        double[] target = getClickedPosition(e);
                        if (target == null) {
                            // Ray missed the volume: fall back to focal-plane intersection.
                            final RealPoint pos = new RealPoint(3);
                            vp.getGlobalMouseCoordinates(pos);
                            target = new double[]{pos.getDoublePosition(0),
                                    pos.getDoublePosition(1),
                                    pos.getDoublePosition(2)};
                        }

                        // Compute target transform: translate so that the clicked world point maps to (cx, cy, 0), i.e,
                        // screen center at the focal plane. SimilarityTransformAnimator adds cX/cY internally, so pass
                        // cX=cY=0 and bake the full translation into the target directly (see resetViewAction note)
                        final AffineTransform3D current = new AffineTransform3D();
                        vp.state().getViewerTransform(current);
                        final double[] viewerPt = new double[3];
                        current.apply(target, viewerPt);

                        if (reactTracingEnabled && renderingOptions.strategy == RecenterStrategy.ADAPTIVE) {
                            // Skip the recenter entirely when the click already lands close enough to the
                            // focal plane that foreshortening error is negligible. This is the common case
                            // once a path settles near the focal plane, and skipping it avoids disrupting
                            // fluid tracing on every single click. Converted to a physical (world-space)
                            // distance via pickRadiusWorld() before comparing
                            final double worldZOffset = tracer.pickRadiusWorld(Math.abs(viewerPt[2]));
                            final double zSpacing = (cal != null && cal.length > 2 && cal[2] > 0) ? cal[2] : 1.0;
                            if (worldZOffset < RECENTER_SKIP_RADIUS_VOXELS * zSpacing) {
                                return;
                            }
                        }

                        final double cx = vp.getDisplay().getWidth() / 2.0;
                        final double cy = vp.getDisplay().getHeight() / 2.0;
                        final AffineTransform3D dest = current.copy();
                        dest.set(current.get(0, 3) + (cx - viewerPt[0]), 0, 3);
                        dest.set(current.get(1, 3) + (cy - viewerPt[1]), 1, 3);
                        dest.set(current.get(2, 3) + (0  - viewerPt[2]), 2, 3);
                        // Calling setTransformAnimator replaces any running animation immediately (interruptible)
                        final SimilarityTransformAnimator animator =
                                new SimilarityTransformAnimator(current, dest, 0, 0, CENTER_ANIMATION_DURATION_MS);
                        vp.setTransformAnimator(animator);

                        if (reactTracingEnabled && renderingOptions.strategy == RecenterStrategy.ADAPTIVE) {
                            // Defer trace-click acceptance until the animation finishes and tiles for the
                            // new focal region have had a chance to stream in (see Tracer#handleClick)
                            final long settleDelayMs = CENTER_ANIMATION_DURATION_MS + RECENTER_SETTLE_BUFFER_MS;
                            // The window is a hard cap: clicks are accepted as soon as the animator has delivered
                            // its final transform (see AbstractTracer#isSceneSettling)
                            tracer.tracingSettleUntilMs = System.currentTimeMillis() + settleDelayMs;
                            tracer.settleDone = animator::isComplete;
                            // The target was resolved before the animation: this click stays valid
                            tracer.settleArmedBy = e;
                            tracer.setTracingStatus(true, "Stabilizing...");
                            // Clears the status once the *latest* settle window is over (cap elapsed or animation
                            // complete). If another recenter fires before this runs, tracingSettleUntilMs will have
                            // been pushed further out and this no-ops, leaving it to the newer timer to clear instead
                            final long expectedSettle = tracer.tracingSettleUntilMs;
                            final javax.swing.Timer settleTimer = new javax.swing.Timer(40, null);
                            settleTimer.addActionListener(ev -> {
                                if (tracer.tracingSettleUntilMs != expectedSettle) {
                                    settleTimer.stop(); // superseded by a newer recenter
                                } else if (!tracer.isSceneSettling()) {
                                    settleTimer.stop();
                                    tracer.setTracingStatus(false, null);
                                }
                            });
                            settleTimer.start();
                        }
                    }
                });
    }

    /** Initializes the path overlay system for drawing traced paths. */
    private void initializePathOverlay(final BigVolumeViewer bvv) {
        if (pathOverlay != null) pathOverlay.dispose();
        pathOverlay = new PathOverlay(adapt(bvv.getViewer()), this, renderingOptions);
    }

    /** Initializes the annotation overlay system for drawing spheres at SNTPoint locations. */
    private void initializeAnnotationOverlay(final BigVolumeViewer bvv) {
        if (annotationOverlay != null) annotationOverlay.dispose();
        annotationOverlay = new AnnotationOverlay(adapt(bvv.getViewer()), this, renderingOptions);
    }

    /**
     * Adapts a BVV {@code VolumeViewerPanel} to the {@link BigViewerPanel} interface
     * so that {@link OverlayRenderer} and {@link AnnotationOverlay.AnnRenderer} can be shared with BDV.
     */
    static BigViewerPanel adapt(final VolumeViewerPanel p) {
        return new BigViewerPanel() {
            @Override public int getDisplayWidth()  { return p.getDisplay().getWidth();  }
            @Override public int getDisplayHeight() { return p.getDisplay().getHeight(); }
            @Override public void addOverlay(final bdv.viewer.OverlayRenderer r)    { p.getDisplay().overlays().add(r); } //NOSONAR
            @Override public void removeOverlay(final bdv.viewer.OverlayRenderer r) { p.getDisplay().overlays().remove(r); } //NOSONAR
            @Override public void getViewerTransform(final AffineTransform3D t) { p.state().getViewerTransform(t); }
            @Override public void getGlobalMouseCoordinates(final RealPoint pos) { p.getGlobalMouseCoordinates(pos); }
            @Override public void requestRepaint() { p.requestRepaint(); }
            @Override public int getCurrentTimepoint() { return p.state().getCurrentTimepoint(); }
        };
    }

    private JToolBar sourceTransformsToolbar(final BvvActions actions) {
        final JToolBar toolbar = createToolbar();
        toolbar.add(GuiUtils.Buttons.toolbarButton(actions.exportTransformedSourceAction(multiSources),
                "<html>Apply the manual transform to a source image and export the result as a TIFF.<br>"
                        + "The image is resampled onto the pixel grid of a chosen reference source."));
        toolbar.addSeparator();
        toolbar.add(GuiUtils.Buttons.toolbarButton(actions.saveTransformAction(multiSources),
                "<html>Save manual transform of a source group to an XML file."));
        toolbar.add(GuiUtils.Buttons.toolbarButton(actions.loadTransformAction(multiSources),
                "<html>Load a previously saved manual transform and apply it to a source group."));
        toolbar.addSeparator();
        toolbar.add(Box.createHorizontalGlue());
        toolbar.addSeparator();
        toolbar.add(GuiUtils.Buttons.help("https://gist.github.com/tferr/2f4dbb7c52df154a6e14a1fecd1e785a"));
        return toolbar;
    }

    private JComponent sntToolbar(final BvvActions actions) {
        final JToolBar toolbar = createToolbar();
        final float SCALING_FACTOR = 1.1f;
        // group 1: tracing controls (none/auto/manual). A real ButtonGroup (rather than the old
        // none-selected-allowed hack): b0 ("No tracing") is the explicit off-state, always selected
        // whenever tracingEnabled is false, including when AbstractTracer#setLockedByPause forces it
        // during a global SNT_PAUSED/TRACING_PAUSED pause - see that method's javadoc.
        if (tracer != null) {
            final ButtonGroup bg1 = new ButtonGroup();
            final JToggleButton b0 = scaledToggleButton(tracer.getDisableTracingAction(),
                    IconFactory.GLYPH.HAND, "No tracing");
            final JToggleButton b1 = scaledToggleButton(tracer.getToggleAction(true),
                    IconFactory.GLYPH.PEN, "Start manual tracing");
            final JToggleButton b2 = scaledToggleButton(tracer.getToggleAction(false),
                    IconFactory.GLYPH.ROUTE, "Start interactive tracing");
            bg1.add(b0);
            bg1.add(b1);
            bg1.add(b2);
            // Non-focusable: See comments on mirrored code in Bdv
            b0.setFocusable(false);
            b1.setFocusable(false);
            b2.setFocusable(false);
            b0.setSelected(true); // matches tracingEnabled's initial false
            tracer.installTracingModeButtons(b0, b1, b2);
            toolbar.add(b0);
            toolbar.add(b1);
            toolbar.add(b2);
            toolbar.addSeparator();
            toolbar.add(Box.createHorizontalGlue());
            toolbar.addSeparator();
        }

        // group 2: annotations/paths
        final JToggleButton toggleAroundCursor = scaledToggleButton(actions.togglePersistentAnnotationsAction(),
                IconFactory.GLYPH.COMPUTER_MOUSE, "Restrict display of annotations around cursor");
        final JToggleButton offsetActivate = scaledToggleButton(actions.setCanvasOffsetAction(),
                IconFactory.GLYPH.MOVE, "Translate annotations from original signal");
        offsetActivate.setDisabledIcon(IconFactory.buttonIcon(IconFactory.GLYPH.MOVE, GuiUtils.Colors.disabledComponentColor(), 1f));

        final JCheckBoxMenuItem toggleVisibility = new JCheckBoxMenuItem(actions.toggleVisibilityAction(toggleAroundCursor, offsetActivate));
        toggleVisibility.setToolTipText("<html>Show/hide annotations.<br>Hold H to temporarily hide annotations.");
        toggleVisibility.setToolTipText("Show/Hide All Annotations");
        IconFactory.assignDoubleIcon(toggleVisibility, IconFactory.GLYPH.EYE, IconFactory.GLYPH.EYE_SLASH, IconFactory.GLYPH.CHECK_DOUBLE);
        toolbar.add(actions.visibilityOptionsButton(toggleVisibility));

        if (tracer != null) {
            // "Re-center while tracing" options button (see AbstractBigViewer.RecenterStrategy)
            final JPopupMenu popupMenu = new JPopupMenu();
            GuiUtils.MenuItems.addSeparator(popupMenu, "Re-center While Tracing:");
            final ButtonGroup buttonGroup = new ButtonGroup();
            for (final RecenterStrategy strategy : RecenterStrategy.values()) {
                final String label = switch (strategy) {
                    case NEVER -> "Never";
                    case ADAPTIVE -> "When Needed (Adaptive)";
                    case ALWAYS -> "Every Click";
                };
                final JCheckBoxMenuItem mi = new JCheckBoxMenuItem(label, strategy == renderingOptions.strategy);
                buttonGroup.add(mi);
                mi.addItemListener(e -> renderingOptions.strategy = strategy);
                popupMenu.add(mi);
            }
            final GuiUtils.Buttons.OptionsButton optionsButton =
                    GuiUtils.Buttons.OptionsButton(IconFactory.GLYPH.LOCATION_CROSSHAIR, SCALING_FACTOR, popupMenu);
            optionsButton.setToolTipText("<html>Choose when to recenter the view on a <i>tracing</i> click:"
                    + "<br>&nbsp;&nbsp;<b>Never</b>: Keep the current view as-is"
                    + "<br>&nbsp;&nbsp;<b>When Needed</b>: Recenter only when needed, pausing briefly to let tiles stream in"
                    + "<br>&nbsp;&nbsp;<b>Every Click</b>: Recenter on every click (best for in-core data)"
                    + "<br>Outside tracing mode, double-click always recenters the view</html>");
            toolbar.add(optionsButton);
        }
        toolbar.add(toggleAroundCursor);
        toolbar.add(offsetActivate);

        toolbar.addSeparator();
        toolbar.add(Box.createHorizontalGlue());
        toolbar.addSeparator();

        // group 3: non-tracing actions: only shown for a true standalone viewer (no SNT/SNTUI at all). Whenever an
        // SNTUI is present, showMarkerManagerAction() redirects to the Bookmarks tab instead of opening this viewer's
        // own floating dialog
        if (getSNT() == null || getSNT().getUI() == null) {
            final JToggleButton markerButton = scaledToggleButton(actions.showMarkerManagerAction(),
                    IconFactory.GLYPH.MARKER, "<html>Show/hide the Markers table.<br>"
                            + "Press M in the viewer to place a marker at the cursor position.");
            // rescale assigned icon to SCALING_FACTOR
            IconFactory.assignIcon(markerButton, IconFactory.GLYPH.MARKER, IconFactory.GLYPH.MARKER, SCALING_FACTOR);
            // Keep button state in sync with frame visibility
            getMarkerManager().getViewerDialogPanel().addComponentListener(new java.awt.event.ComponentAdapter() {
                @Override
                public void componentShown(java.awt.event.ComponentEvent e) {
                    markerButton.setSelected(true);
                }

                @Override
                public void componentHidden(java.awt.event.ComponentEvent e) {
                    markerButton.setSelected(false);
                }
            });
            toolbar.add(markerButton);
            toolbar.addSeparator();
            toolbar.add(Box.createHorizontalGlue());
            toolbar.addSeparator();
        }

        // group 4: options and settings: these buttons are made more discrete and not scaled
        final JButton options = GuiUtils.Buttons.toolbarButton(actions.PathRenderingOptionsAction(),
                "Set rendering options of annotations");
        IconFactory.assignIcon(options, IconFactory.GLYPH.SLIDERS, IconFactory.GLYPH.SLIDERS, SCALING_FACTOR); // rescale icons to SCALING_FACTOR
        toolbar.add(options);
        if (snt != null) {
            final JButton sync = GuiUtils.Buttons.toolbarButton(actions.syncPathManagerAction(),
                    "Sync Path Manager changes");
            // for whatever reason the sync button seems too large: we'll reduce its size a tad bit
            IconFactory.assignIcon(sync, IconFactory.GLYPH.SYNC, IconFactory.GLYPH.SYNC, SCALING_FACTOR  * .9f);
            toolbar.add(sync);
        } else {
            toolbar.add(optionsButton(actions));
        }

        if (tracer != null) {
            final JPanel panel = new JPanel(new BorderLayout());
            panel.add(toolbar, BorderLayout.NORTH);
            // tracingStatusRow()/optionsButton(): inherited from AbstractBigViewer (shared with Bdv)
            panel.add(tracingStatusRow(actions, tracer), BorderLayout.SOUTH);
            return panel;
        }
        return toolbar;
    }

    private JToggleButton scaledToggleButton(final Action action, final IconFactory.GLYPH glyph, final String tooltipText) {
        return scaledToggleButton(action, glyph, null, tooltipText);
    }

    private JToggleButton scaledToggleButton(final Action action, final IconFactory.GLYPH glyph, final Color color, final String tooltipText) {
        final JToggleButton button = new JToggleButton(action);
        button.setText(null);
        IconFactory.assignIcon(button, glyph, color, 1.1f);
        button.setToolTipText(tooltipText);
        return button;
}

    /**
     * Script friendly method to add a supported object ({@link Tree},
     * {@link DirectedWeightedGraph}, {@link Path}) to the viewer overlay.
     * Collections are also supported, which is an effective way of adding
     * multiple items since the scene is only updated once all items
     * have been added.
     *
     * @param object the object to be added; null is silently ignored
     * @throws IllegalArgumentException if object is not a supported type
     */
    @Override
    public void add(final Object object) {
        add(object, true);
    }

    /**
     * Internal dispatcher with deferred sync support. Extends the parent's
     * handling with support for {@link Path} objects and null-tolerant behavior.
     */
    @Override
    protected void add(final Object object, final boolean updateScene) {
        switch (object) {
            case null -> SNTUtils.log("Null object ignored for scene addition");
            case Tree tree1 -> addTree(tree1, updateScene);
            case Path path -> {
                final Tree tree = new Tree();
                tree.add(path);
                addTree(tree, updateScene);
            }
            case DirectedWeightedGraph directedWeightedGraph -> {
                final Tree tree = directedWeightedGraph.getTree();
                tree.setColor(SNTColor.getDistinctColors(1)[0]);
                addTree(tree, updateScene);
            }
            case Collection<?> collection -> addCollection(collection, updateScene);
            default -> throw new IllegalArgumentException("Unsupported object: " + object.getClass().getName());
        }
    }

    /**
     * Loads reconstruction files and adds them to the viewer with live progress
     * feedback. Files are loaded one at a time on a background thread; the viewer
     * scene is updated after each file so the user sees trees appearing
     * incrementally. The progress bar in the SNT Annotations card tracks progress.
     *
     * @param reconstructionFiles the reconstruction files (SWC, JSON, etc.) to load
     */
    @Override
    public void add(final java.io.File[] reconstructionFiles) {
        if (reconstructionFiles == null || reconstructionFiles.length == 0) return;
        new SwingWorker<Void, Tree>() {
            @Override
            protected Void doInBackground() {
                final ColorRGB[] colors = SNTColor.getDistinctColors(reconstructionFiles.length);
                if (reconstructionFiles.length > 50) {
                    getRenderingOptions().setUsePathRadius(false);
                    getRenderingOptions().setThicknessMultiplier(.1f);
                    getRenderingOptions().setDisplayRadii(false);
                }
                for (int i = 0; i < reconstructionFiles.length; i++) {
                    final File f = reconstructionFiles[i];
                    updateStatus("Loading " + f.getName() + "...", i, reconstructionFiles.length);
                    try {
                        final Collection<Tree> trees = Tree.listFromFile(f.getAbsolutePath());
                        if (trees != null) {
                            final int finalI = i;
                            trees.forEach(tree -> tree.setColor(colors[finalI]));
                            publish(trees.toArray(new Tree[0]));
                        }
                    } catch (final Exception ex) {
                        SNTUtils.log("BVV: could not load " + f.getName() + ": " + ex.getMessage());
                    }
                }
                return null;
            }

            @Override
            protected void process(final java.util.List<Tree> chunk) {
                // Called on EDT with batched trees: Add without individual repaints,
                // then sync once per chunk for a single repaint per publish() batch.
                for (final Tree t : chunk)
                    addTree(t, false);
                syncOverlays();
            }

            @Override
            protected void done() {
                updateStatus("", 0, 0); // clear / hide progress bar
            }
        }.execute();
    }

    /**
     * @see AbstractBigViewer#resyncCalibrationFromActiveSource()
     */
    @Override
    public void resyncCalibrationFromActiveSource() {
        if (tracer != null) tracer.forceSyncFromActiveSource();
    }

    /**
     * Updates the viewer display to reflect changes in rendered trees and paths.
     * This method should be called after modifying the collection of rendered objects
     * to ensure the display is synchronized.
     */
    @Override
    public void syncOverlays() {
        if (pathOverlay != null) pathOverlay.updatePaths();
        if (annotationOverlay != null) annotationOverlay.updateScene();
    }

    @Override
    public AnnotationOverlay annotations() {
        // No live viewer yet (e.g. called before show()): overlay creation needs a
        // real BigVolumeViewer, so defer rather than NPE-ing inside initializeAnnotationOverlay()
        if (currentBvv == null) return null;
        if (annotationOverlay == null) initializeAnnotationOverlay(currentBvv);
        return annotationOverlay;
    }

    /**
     * Forces a repaint of the viewer, updating volume renderings but not overlays.
     */
    @Override
    public void repaint() {
        if (currentBvv != null) {
            currentBvv.getViewer().requestRepaint();
        }
    }

    /**
     * Resets the viewer to a fit-to-viewport transform, centering the loaded volume in the canvas. Equivalent to the
     * Reset button in Camera Controls. Does nothing if no volume has been loaded.
     */
    @Override
    public void resetView() {
        if (currentBvv == null || bvvHandle == null) return;
        final VolumeViewerPanel viewerPanel = currentBvv.getViewer();
        final AffineTransform3D current = new AffineTransform3D();
        viewerPanel.state().getViewerTransform(current);
        final int cw = viewerPanel.getDisplay().getWidth();
        final int ch = viewerPanel.getDisplay().getHeight();
        final AffineTransform3D target;
        if (cal != null && dims != null && cw > 0 && ch > 0) {
            final double px = cal[0] > 0 ? cal[0] : 1;
            final double py = cal[1] > 0 ? cal[1] : 1;
            final double pz = cal[2] > 0 ? cal[2] : 1;
            final double physW = dims[0] * px;
            final double physH = dims[1] * py;
            final double physZ = dims[2] * pz;
            final double scale = Math.min(cw / physW, ch / physH);
            target = new AffineTransform3D();
            target.set(scale, 0, 0);
            target.set(scale, 1, 1);
            target.set(scale, 2, 2);
            target.set(cw / 2.0 - scale * (origin()[0] + physW / 2.0), 0, 3);
            target.set(ch / 2.0 - scale * (origin()[1] + physH / 2.0), 1, 3);
            target.set(-scale * (origin()[2] + physZ / 2.0), 2, 3);
        } else {
            target = new AffineTransform3D();
        }
        viewerPanel.setTransformAnimator(
                new SimilarityTransformAnimator(current, target, 0, 0, 200));
    }

    /**
     * Retrieves the current scene as an image.
     *
     * @return the bitmap image of the current scene
     */
    @Override
    public ImagePlus snapshot() {
        return snapshot("current");
    }

    /**
     * Retrieves the specified scene view as an image.
     * <b>Must be called from a non-EDT thread</b> (e.g. a script or SwingWorker),
     * otherwise the render latch will time out.
     *
     * @param viewMode the view mode (case-insensitive): {@code "xy"}, {@code "xz"},
     *                 {@code "yz"}, {@code "default"} (fit-to-viewport), or
     *                 {@code "current"} (scene as-is).
     * @return the bitmap image of the scene view, or {@code null} if the viewer
     * is not initialized
     */
    public ImagePlus snapshot(final String viewMode) {
        if (currentBvv == null) return null;
        if (SwingUtilities.isEventDispatchThread())
            throw new IllegalStateException("snapshot() must not be called from the EDT");
        final String vMode = (viewMode == null) ? "current" : viewMode.strip().toLowerCase();
        final VolumeViewerPanel viewerPanel = currentBvv.getViewer();

        // Save transform for restore after non-current modes
        final AffineTransform3D savedTransform = new AffineTransform3D();
        viewerPanel.state().getViewerTransform(savedTransform);

        if (!"current".equals(vMode)) {
            // Apply the new transform on the EDT and wait for it to complete
            final AffineTransform3D target = computeAlignTransform(vMode);
            if (target != null) {
                try {
                    GuiUtils.runOnEDT(() -> viewerPanel.state().setViewerTransform(target));
                } catch (final RuntimeException ex) {
                    SNTUtils.log("Could not apply alignment transform: " + ex);
                }
            }
        }

        final ImagePlus result = screenshotImp();
        if (!"current".equals(vMode)) {
            try {
                GuiUtils.runOnEDT(() -> {
                    viewerPanel.state().setViewerTransform(savedTransform);
                    viewerPanel.requestRepaint();
                });
            } catch (final RuntimeException ex) {
                SNTUtils.log("Could not restore viewer transform: " + ex);
            }
        }
        if (result != null) {
            result.setTitle("BVV-" + vMode);
        }
        return result;
    }

    /**
     * Captures the current canvas as a {@link ImagePlus}.
     * Waits up to 3 s for the renderer to deliver a fresh frame.
     * Must be called from a non-EDT thread.
     */
    private ImagePlus screenshotImp() {
        if (currentBvv == null) return null;
        final VolumeViewerPanel viewerPanel = currentBvv.getViewer();
        final java.awt.Component canvas = viewerPanel.getDisplayComponent();
        final java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(1);
        final bdv.viewer.TransformListener<AffineTransform3D> renderListener =
                t -> latch.countDown();
        viewerPanel.renderTransformListeners().add(renderListener);
        viewerPanel.requestRepaint();
        try {
            latch.await(3, java.util.concurrent.TimeUnit.SECONDS);
            // Brief pause: renderTransformListener fires when BVV writes the transform,
            // slightly before the GLJPanel has finished painting
            Thread.sleep(50);
        } catch (final InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } finally {
            viewerPanel.renderTransformListeners().remove(renderListener);
        }
        // Preferred: read the pixels back on the GL thread, right after BVV has drawn its frame. Painting a
        // GLJPanel into an off-screen Graphics (below) is not reliable: it may return stale/empty (noisy) content
        final ImagePlus imp = BvvUtils.readBackFrame(viewerPanel);
        if (imp != null) return imp;
        SNTUtils.log("BVV snapshot: GL read-back failed. Falling back to component painting");
        return ImpUtils.fromComponent("BVV Snapshot", canvas);
    }

    /**
     * @return a reference to the viewer's frame.
     */
    @Override
    public VolumeViewerFrame getViewerFrame() {
        return (currentBvv == null) ? null : currentBvv.getViewerFrame();
    }

    @Override
    protected JSplitPane getViewerSplitPanel() {
        return (currentBvv==null) ? null : currentBvv.getViewerFrame().getSplitPanel();
    }

    /**
     * @return a reference to the viewer's options.
     */
    public BvvOptions getOptions() {
        return options;
    }

    /**
     * @return a reference to the underlying BigVolumeViewer instance.
     */
    public BigVolumeViewer getViewer() {
        return currentBvv;
    }

    /**
     * @return a reference to the viewer's panel.
     */
    public VolumeViewerPanel getViewerPanel() {
        return (currentBvv == null) ? null : currentBvv.getViewer();
    }

    @Override
    protected void applyAutoBrightness(final BrightnessScope scope) {
        final VolumeViewerPanel vp = getViewerPanel();
        if (vp == null) return;
        ViewerSettingsUtils.applyBrightnessScope(scope, vp.state(), vp.getConverterSetups(), getCurrentSource(), "BVV");
    }

    /**
     * Gets the path rendering options for controlling thickness, transparency, etc.
     *
     * @return the rendering options
     */
    @Override
    public PathRenderingOptions getRenderingOptions() {
        return renderingOptions;
    }

    // ── Implementations of AbstractBigViewer abstract methods ──

    @Override
    public boolean isOpen() {
        return currentBvv != null && currentBvv.getViewerFrame() != null
                && currentBvv.getViewerFrame().isDisplayable();
    }

    @Override
    public int getViewerWidth() {
        final VolumeViewerPanel p = getViewerPanel();
        return (p == null) ? 0 : p.getDisplay().getWidth();
    }

    @Override
    public int getViewerHeight() {
        final VolumeViewerPanel p = getViewerPanel();
        return (p == null) ? 0 : p.getDisplay().getHeight();
    }

    @Override
    public Component getViewerCanvas() {
        final VolumeViewerPanel p = getViewerPanel();
        return (p == null) ? null : p.getDisplay().getComponent();
    }

    @Override
    public AffineTransform3D getViewerTransform() {
        final AffineTransform3D t = new AffineTransform3D();
        if (getViewerPanel() != null)
            getViewerPanel().state().getViewerTransform(t);
        return t;
    }

    @Override
    protected bdv.viewer.SynchronizedViewerState getViewerState() {
        final VolumeViewerPanel p = getViewerPanel();
        return (p == null) ? null : p.state();
    }

    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    protected void addSceneSource(final bdv.viewer.Source<?> source, final double min, final double max) {
        if (bvvHandle == null) throw new IllegalStateException("The viewer is not open");
        // Pyramid-aware (block-streaming) rendering, as for other multi-resolution sources
        BvvUtils.preferMultiResolutionIfSafe(source, 0);
        final BvvStackSource<?> added = BvvFunctions.show((bdv.viewer.Source) source, 1,
                bvv.vistools.Bvv.options().addTo(bvvHandle));
        added.setDisplayRange(min, max);
        multiSources.add(new BvvMultiSource(added));
    }

    @Override
    protected bdv.viewer.ConverterSetups getConverterSetups() {
        final VolumeViewerPanel p = getViewerPanel();
        return (p == null) ? null : p.getConverterSetups();
    }

    @Override
    protected String getSettingsTag() {
        return "bvv";
    }

    @Override
    protected void loadViewerSettings(final String path) throws Exception {
        java.io.File remapped = null;
        try {
            remapped = ViewerSettingsUtils.remapIds(new java.io.File(path), setupIdToName());
            currentBvv.loadSettings(remapped.getAbsolutePath());
        } finally {
            if (remapped != null && !remapped.getPath().equals(path)) remapped.delete();
        }
    }

    @Override
    protected void saveViewerSettings(final String path) throws Exception {
        currentBvv.saveSettings(path);
        ViewerSettingsUtils.tagSourceNames(new java.io.File(path), setupIdToName());
    }

    @Override
    protected void showShortcuts(final GuiUtils gui) {
        gui.showKeyboardShortcuts(
                new InputMap[] {
                        currentBvv.getViewerFrame().getKeybindings().getConcatenatedInputMap(),
                        currentBvv.getViewer().getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
                },
                currentBvv.getViewerFrame().getKeybindings().getConcatenatedActionMap(),
                currentBvv.getViewer().getActionMap() // picks up snt-add-marker, snt-bvv-snapshot
        );
    }

    @Override
    protected double[] getCamParams() {
        if (pathOverlay == null) return super.getCamParams();
        final var r = pathOverlay.overlayRenderer;
        return new double[] { r.dCam, r.nearClip, r.farClip };
    }

    @Override
    protected void applyCamParams(final double dCam, final double nearClip, final double farClip) {
        // vp.setCamParams() is what actually controls the BVV volume clipping
        getViewerPanel().setCamParams(dCam, nearClip, farClip);
        if (pathOverlay != null) {
            pathOverlay.overlayRenderer.dCam = dCam;
            pathOverlay.overlayRenderer.nearClip = nearClip;
            pathOverlay.overlayRenderer.farClip = farClip;
        }
        if (annotationOverlay != null)
            annotationOverlay.setCamParams(dCam, nearClip, farClip);
        if (tracer != null && tracer.tracingOverlay != null)
            tracer.tracingOverlay.setCamParams(dCam, nearClip, farClip);
    }

    /** World position of the first voxel (x, y, z) of the displayed volume: non-zero for sources with offset origins (e.g., OME-Zarr in world coordinates) */
    private double[] origin() {
        return primarySourceTranslation();
    }

    // Camera params (dCam, near, far) saved when a slab is set without slab controls (uncalibrated data)
    private double[] slabSavedCam;

    /**
     * Detects which world axis (0=X, 1=Y, 2=Z) is aligned with viewer-depth (row 2 of the viewer transform), or -1
     * if the view is not aligned to one of the three canonical planes (free/oblique rotation). Exactly one column of
     * row 2 should account for the full scale, with the other two near 0.
     */
    private static int canonicalDepthAxis(final AffineTransform3D t) {
        final double scale = Math.sqrt(
                t.get(0, 0) * t.get(0, 0) + t.get(1, 0) * t.get(1, 0) + t.get(2, 0) * t.get(2, 0));
        if (scale <= 0) return -1;
        final double tol = scale * 0.01;
        int axis = -1;
        for (int k = 0; k < 3; k++) {
            final double v = Math.abs(t.get(2, k));
            if (Math.abs(v - scale) <= tol) {
                if (axis != -1) return -1; // more than one axis near full scale: ambiguous
                axis = k;
            } else if (v > tol) {
                return -1; // significant but not full-scale: an oblique rotation
            }
        }
        return axis;
    }

    /** Bridge to the Slab View controls (null when they are not available). */
    private interface SlabUi {
        void set(double center, double thickness);
        void clear();
    }
    private SlabUi slabUi;

    /**
     * Restricts rendering to a slab of the specified thickness centered on the
     * plane currently in focus (the plane at the center of the viewer). Only
     * the slab is rendered, which for tile-streamed sources (e.g., remote
     * OME-Zarr) restricts loading to the blocks intersecting it. The view must
     * be aligned to a canonical plane (XY, XZ or ZY), see
     * {@link #setSlab(double, double)}.
     * <p>
     * Must be called from the EDT (see {@code pysnt.run_on_edt()}). For
     * calibrated volumes this drives the <i>Slab View</i> controls, which
     * stay in sync; the center is snapped to the voxel size along the viewing
     * axis.
     * </p>
     *
     * @param thickness slab thickness in calibrated units (e.g., &micro;m)
     * @throws IllegalStateException if the view is not aligned to a canonical
     *                               plane
     * @throws IllegalArgumentException if thickness is not positive
     * @see #clearSlab()
     */
    public void setSlab(final double thickness) {
        setSlab(Double.NaN, thickness);
    }

    /**
     * Restricts rendering to a slab of the specified thickness centered on a
     * position along the current viewing axis. The view is moved so that the
     * slab center is the plane in focus. The viewing axis is the one the view
     * is currently aligned to (Z for the default XY view). Paths are clipped
     * to the slab as well, unless <i>Slab Paths</i> was explicitly switched
     * off in the controls. The thickness is clamped to the range allowed by
     * the controls (one voxel to the full extent of the volume).
     * <p>
     * Must be called from the EDT (see {@code pysnt.run_on_edt()}). For
     * calibrated volumes this drives the <i>Slab View</i> controls, which
     * stay in sync; the center is snapped to the voxel size along the viewing
     * axis.
     * </p>
     *
     * @param center    slab center along the viewing axis, in calibrated units.
     *                  NaN keeps the plane currently in focus
     * @param thickness slab thickness in calibrated units (e.g., &micro;m)
     * @throws IllegalStateException if the view is not aligned to a canonical
     *                               plane (XY, XZ or ZY)
     * @throws IllegalArgumentException if thickness is not positive
     * @see #clearSlab()
     */
    public void setSlab(final double center, final double thickness) {
        if (!(thickness > 0))
            throw new IllegalArgumentException("Slab thickness must be positive");
        final VolumeViewerPanel vp = getViewerPanel();
        final AffineTransform3D t = new AffineTransform3D();
        vp.state().getViewerTransform(t);
        final int axis = canonicalDepthAxis(t);
        if (axis < 0)
            throw new IllegalStateException("Slab needs a view aligned to a canonical plane (XY/XZ/ZY)");
        // Calibrated volumes: the Slab View controls are the single source of truth. Driving them keeps
        // toggle, position, thickness and Slab Paths in sync with the scene, whoever changed the slab
        if (slabUi != null) {
            slabUi.set(center, thickness);
            return;
        }
        // Fallback (no slab controls, i.e., uncalibrated data): apply the camera clipping directly
        final double signedDepthScale = t.get(2, axis);
        final double scale = Math.sqrt(t.get(0, 0) * t.get(0, 0) + t.get(1, 0) * t.get(1, 0)
                + t.get(2, 0) * t.get(2, 0));
        // World coordinate of the plane in focus, along the depth axis
        double zCenter = -t.get(2, 3) / signedDepthScale;
        if (!Double.isNaN(center)) {
            zCenter = center;
            t.set(-signedDepthScale * zCenter, 2, 3);
            vp.state().setViewerTransform(t);
        }
        final double half = thickness / 2.0;
        final double[] cam = getCamParams();
        if (slabSavedCam == null) slabSavedCam = cam.clone();
        final double screenHalf = scale * half;
        applyCamParams(cam[0], screenHalf, screenHalf);
        renderingOptions.setSlabZBounds(zCenter - half, zCenter + half);
        renderingOptions.setClipPathsToSlab(true);
        syncOverlays();
        vp.requestRepaint();
    }

    /**
     * Removes the slab set by {@link #setSlab(double)} (restoring the camera
     * clipping in place before the slab was set).
     * <p>
     * Must be called from the EDT (see {@code pysnt.run_on_edt()}).
     * </p>
     */
    public void clearSlab() {
        if (slabUi != null) {
            slabUi.clear();
            return;
        }
        if (slabSavedCam != null) {
            applyCamParams(slabSavedCam[0], slabSavedCam[1], slabSavedCam[2]);
            slabSavedCam = null;
        }
        renderingOptions.clearSlabZBounds();
        renderingOptions.setClipPathsToSlab(false);
        renderingOptions.setClipAnnotationsToSlab(false);
        syncOverlays();
        getViewerPanel().requestRepaint();
    }

    /**
     * Gets the slab set by {@link #setSlab(double)}.
     *
     * @return the slab bounds {min, max} along the viewing axis, in calibrated
     *         units, or null if no slab is active
     */
    public double[] getSlab() {
        return (renderingOptions.isSlabActive())
                ? new double[]{renderingOptions.getSlabZMin(), renderingOptions.getSlabZMax()} : null;
    }

    /**
     * Gets the world axis currently aligned with the viewing (depth) direction,
     * i.e., the axis along which {@link #getSlab()} bounds are expressed.
     *
     * @return 0 (X), 1 (Y) or 2 (Z), or -1 if the view is not aligned to one of
     *         the canonical planes (XY, XZ or ZY)
     */
    public int getSlabAxis() {
        final AffineTransform3D t = new AffineTransform3D();
        getViewerPanel().state().getViewerTransform(t);
        return canonicalDepthAxis(t);
    }

    @Override
    protected void awaitRender(final Runnable trigger, final long settleMillis) throws InterruptedException {
        final VolumeViewerPanel vp = getViewerPanel();
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final bdv.viewer.TransformListener<AffineTransform3D> listener = t -> latch.countDown();
        // Listener goes in first so that a fast render cannot be missed
        vp.renderTransformListeners().add(listener);
        try {
            trigger.run();
            latch.await(5, java.util.concurrent.TimeUnit.SECONDS);
            Thread.sleep(50); // brief pause for GL paint to finish
        } finally {
            vp.renderTransformListeners().remove(listener);
        }
    }

    @Override
    protected SourceAndConverter<?> getCurrentSource() {
        final VolumeViewerPanel p = getViewerPanel();
        return p == null ? null : p.state().getCurrentSource();
    }

    @Override
    protected void disposeViewer() {
        SNTUtils.log("BVV: disposing viewer");
        slabUi = null;
        slabSavedCam = null;
        final VolumeViewerPanel vp = getViewerPanel();
        final VolumeViewerFrame frame = getViewerFrame();
        stopFrameProfiling();
        if (tracer != null) tracer.dispose();
        if (vp != null && sceneOverlay != null) vp.getDisplay().overlays().remove(sceneOverlay);
        if (pathOverlay != null) pathOverlay.dispose();
        if (annotationOverlay != null) annotationOverlay.dispose();
        if (vp != null) {
            final List<SourceAndConverter<?>> streamed;
            synchronized (streamedSources) {
                streamed = new ArrayList<>(streamedSources);
                streamedSources.clear();
            }
            BvvUtils.releaseSources(streamed);
            vp.stop(); // VolumeViewerFrame#dispose() alone does not stop the render/tile-streaming thread
        }
        multiSources.clear();
        secondaryLayerSource = null;
        if (frame != null) {
            if (SwingUtilities.isEventDispatchThread()) frame.dispose();
            else SwingUtilities.invokeLater(frame::dispose);
        }
    }

    @Override
    protected Action getViewerAction(final String name) {
        final VolumeViewerFrame f = getViewerFrame();
        return f == null ? null : f.getKeybindings().getConcatenatedActionMap().get(name);
    }

    @Override
    public void addMouseListenerToDisplay(final java.awt.event.MouseListener ml) {
        final VolumeViewerPanel vp = getViewerPanel();
        if (vp != null) vp.getDisplay().getComponent().addMouseListener(ml);
    }

    /**
     * Computes a viewer transform aligned to a canonical plane, scaled to fit
     * the volume in the current viewport. Used by snapshot() for off-screen
     * rendering; the interactive toolbar uses getViewerAction() instead.
     *
     * @param vMode "xy" (or "default"), "xz", "yz"
     * @return the target transform, or null if not ready
     */
    private AffineTransform3D computeAlignTransform(final String vMode) {
        final VolumeViewerPanel vp = getViewerPanel();
        final int cw = vp == null ? 0 : vp.getDisplay().getWidth();
        final int ch = vp == null ? 0 : vp.getDisplay().getHeight();
        if (cw <= 0 || ch <= 0 || cal == null || dims == null) return null;
        final double px = cal[0] > 0 ? cal[0] : 1;
        final double py = cal[1] > 0 ? cal[1] : 1;
        final double pz = cal[2] > 0 ? cal[2] : 1;
        final double physX = dims[0] * px, physY = dims[1] * py, physZ = dims[2] * pz;
        // World coordinates of the volume center
        final double cX = origin()[0] + physX / 2.0, cY = origin()[1] + physY / 2.0, cZ = origin()[2] + physZ / 2.0;
        final AffineTransform3D t = new AffineTransform3D();
        switch (vMode) {
            case "default", "xy" -> {
                final double s = Math.min(cw / physX, ch / physY);
                t.set(s, 0, 0); t.set(s, 1, 1); t.set(s, 2, 2);
                t.set(cw / 2.0 - s * cX, 0, 3);
                t.set(ch / 2.0 - s * cY, 1, 3);
                t.set(-s * cZ, 2, 3);
            }
            case "xz" -> {
                final double s = Math.min(cw / physX, ch / physZ);
                t.set(s, 0, 0); t.set(s, 2, 1); t.set(s, 1, 2);
                t.set(cw / 2.0 - s * cX, 0, 3);
                t.set(ch / 2.0 - s * cZ, 1, 3);
                t.set(-s * cY, 2, 3);
            }
            case "yz" -> {
                final double s = Math.min(cw / physZ, ch / physY);
                t.set(s, 2, 0); t.set(s, 1, 1); t.set(s, 0, 2);
                t.set(cw / 2.0 - s * cZ, 0, 3);
                t.set(ch / 2.0 - s * cY, 1, 3);
                t.set(-s * cX, 2, 3);
            }
            default -> { return null; }
        }
        return t;
    }

    @Override
    protected void setViewerTransformImmediate(final AffineTransform3D target) {
        final VolumeViewerPanel p = getViewerPanel();
        if (p != null) p.state().setViewerTransform(target);
    }

    @Override
    public void setViewerTransform(final AffineTransform3D target, final long durationMs) {
        final VolumeViewerPanel p = getViewerPanel();
        if (p == null) return;
        final AffineTransform3D current = getViewerTransform();
        final bdv.viewer.animate.SimilarityTransformAnimator animator =
                new bdv.viewer.animate.SimilarityTransformAnimator(current, target, 0, 0, durationMs);
        p.setTransformAnimator(animator);
        // A click landing while this animation is still interpolating would resolve against a stale
        // transform (see AbstractTracer#handleClick's settle check). This viewer's own recenter-on-click
        // gesture arms that window itself; this covers every other caller (flyTo(), BookmarkManager,
        // SeedManager, GuidedTutorial#rotate(), ...) the same way.
        if (tracer != null && durationMs > 0) {
            tracer.tracingSettleUntilMs = System.currentTimeMillis() + durationMs + RECENTER_SETTLE_BUFFER_MS;
            tracer.settleDone = animator::isComplete;
        }
    }

    @Override
    public void showViewerMessage(final String msg) {
        if (currentBvv != null) currentBvv.getViewer().showMessage(msg);
    }

    @Override
    protected double[] resolveCursorWorldPosition() {
        // Same depth resolution as tracing clicks (visible-depth heuristic), instead of the focal plane
        return (tracer != null) ? tracer.resolveClickWorldPosition(null) : super.resolveCursorWorldPosition();
    }

    @Override
    protected org.scijava.ui.behaviour.util.InputActionBindings getKeybindings() {
        final VolumeViewerFrame vf = getViewerFrame();
        return (vf == null) ? null : vf.getKeybindings();
    }

    @Override
    public void getGlobalMouseCoordinates(final RealPoint pos) {
        if (currentBvv != null) currentBvv.getViewer().getGlobalMouseCoordinates(pos);
    }

    /**
     * Returns the world-space endpoints of the perspective ray through the current mouse cursor position:
     * result[0] = near-clip world point, result[1] = far-clip world point. Returns null if the mouse is
     * outside the display or the viewer is not initialized.
     *
     * <p>The ray correctly accounts for BVV's perspective projection ({@code pf = dCam/(dCam+viewerZ)}),
     * giving a well-defined 3D ray for every screen pixel regardless of where the volume's focal plane sits.
     * Use this instead of {@link #getGlobalMouseCoordinates} when the Z coordinate of the picked point is
     * important (e.g. landmark placement).
     */
    public double[][] findClickRay() {
        return findClickRay(null);
    }

    private double[][] findClickRay(final java.awt.Point screenPt) {
        if (pathOverlay == null) return null;
        final double dCam = pathOverlay.overlayRenderer.dCam;
        final double near = pathOverlay.overlayRenderer.nearClip;
        final double far = pathOverlay.overlayRenderer.farClip;
        return BvvUtils.findClickRay(getViewerPanel(), dCam, near, far, screenPt);
    }

    /**
     * Finds the world-space point of maximum intensity along the perspective ray
     * through the current mouse cursor position.
     * <p>
     * Casts a ray from the near clip plane to the far clip plane, samples the
     * active source at 0.5-voxel intervals, and refines the peak location to
     * sub-voxel accuracy via a 3-point parabola fit. Use this for landmark
     * placement when the Z coordinate from the focal plane alone is unreliable.
     *
     * @return world-space [x, y, z] of the intensity maximum, or null if the
     * ray misses the volume, the mouse is outside the display, or no
     * source is loaded
     */
    public double[] findClickRayMaxima() {
        return findClickRayMaxima(null);
    }

    /** As {@link #findClickRayMaxima()}, through an explicit display-space screen point (null: live pointer) */
    private double[] findClickRayMaxima(final java.awt.Point screenPt) {
        final long t0 = BvvProfiler.start();
        try {
            final double[][] ray = findClickRay(screenPt);
            return (ray == null) ? null : findRayMaxima(ray);
        } finally {
            BvvProfiler.stop("findClickRayMaxima", t0);
        }
    }

    /**
     * Finds the world-space point of maximum intensity along the perspective ray through the
     * center of the viewer's display, i.e. whatever is actually visible at the middle of the
     * screen right now, at whatever depth its signal peaks. Same search as
     * {@link #findClickRayMaxima()}, but along the optical axis rather than through the mouse.
     *
     * @return world-space [x, y, z] of the intensity maximum, or null if the ray misses the
     * volume, the viewer is unavailable, or no source is loaded
     */
    public double[] findSceneCenterMaxima() {
        final double[][] ray = findCenterRay();
        return (ray == null) ? null : findRayMaxima(ray);
    }

    /**
     * Shared ray-sampling logic behind {@link #findClickRayMaxima()} and
     * {@link #findSceneCenterMaxima()}: samples the active source(s) along {@code ray} at
     * 0.5-voxel intervals and refines the peak location to sub-voxel accuracy via a 3-point
     * parabola fit, escalating the search radius (tight, then wide, then the full ray) until a
     * significant peak is found.
     *
     * @param ray the near/far world-space endpoints to sample along, e.g. from
     *            {@link #findClickRay()} or {@link #findCenterRay()}
     * @return world-space [x, y, z] of the intensity maximum, or null if no source is loaded
     * or no peak is found anywhere along the ray
     */
    private double[] findRayMaxima(final double[][] ray) {
        if (pathOverlay == null) return null;
        final double near = pathOverlay.overlayRenderer.nearClip;
        final double far  = pathOverlay.overlayRenderer.farClip;
        final VolumeViewerPanel vp = getViewerPanel();
        if (vp == null) return null;
        final int tp = vp.state().getCurrentTimepoint();
        // focalT: parametric t where viewerZ = 0 (the focal plane).
        // viewerZ is linear along the ray: -nearClip at t=0, +farClip at t=1.
        final double focalT = near / (near + far);
        // Use the current source if the user has explicitly selected it and it is visible (e.g. clicked channel
        // 2 in the sources panel to adjust its LUT). Otherwise,  sample all visible sources
        final java.util.Set<bdv.viewer.SourceAndConverter<?>> visible =
                vp.state().getVisibleAndPresentSources();
        final bdv.viewer.SourceAndConverter<?> current = vp.state().getCurrentSource();
        final java.util.Collection<bdv.viewer.SourceAndConverter<?>> toSample =
                (current != null && visible.contains(current))
                ? java.util.Collections.singleton(current)
                : visible;
        final double[] result = searchPeakWithFallbacks(toSample, tp, focalT, ray, vp, near, far, PICK_BUDGET_NANOS);
        final double[] peak = (result == null) ? null : new double[]{result[0], result[1], result[2]};
        return peak;
    }

    /**
     * Returns the world-space endpoints of the perspective ray through the center of the
     * viewer's display (its optical axis). Unlike {@link #findClickRay()}, this does not
     * depend on the mouse cursor.
     *
     * @return a 2x3 array { nearWorld, farWorld } in world coordinates, or null if the viewer
     * state is unavailable
     */
    public double[][] findCenterRay() {
        if (pathOverlay == null) return null;
        final double dCam = pathOverlay.overlayRenderer.dCam;
        final double near = pathOverlay.overlayRenderer.nearClip;
        final double far = pathOverlay.overlayRenderer.farClip;
        return BvvUtils.findCenterRay(getViewerPanel(), dCam, near, far);
    }

    /**
     * The world-space point currently at the center of this viewer's display: the intensity-peak
     * result of {@link #findSceneCenterMaxima()} when available, otherwise the same focal-plane
     * fallback used by {@link AbstractBigViewer#getSceneCenter()}.
     */
    @Override
    public SNTPoint getSceneCenter() {
        final double[] peak = findSceneCenterMaxima();
        return (peak == null) ? super.getSceneCenter() : new PointInImage(peak[0], peak[1], peak[2]);
    }

    /**
     * Searches all of {@code toSample} for the highest-value ray-max peak within {@code searchRadiusVoxels}.
     *
     * @return {@code {x, y, z, normalizedValue}}, or null if no source produced any peak at all
     */
    private double[] searchPeakAcrossSources(final java.util.Collection<bdv.viewer.SourceAndConverter<?>> toSample,
                                             final int tp, final double focalT, final double[][] ray,
                                             final VolumeViewerPanel vp, final double near, final double far,
                                             final double searchRadiusVoxels, final long deadlineNanos) {
        double[] bestPeak = null;
        double   bestVal  = Double.NEGATIVE_INFINITY;
        final bdv.viewer.ConverterSetups converterSetups = (bvvHandle != null) ? bvvHandle.getConverterSetups() : null;
        for (final bdv.viewer.SourceAndConverter<?> sac : toSample) {
            final bdv.viewer.Source<?> src = sac.getSpimSource();
            final int level = BvvUtils.bestMipLevel(vp, src, tp, pathOverlay.overlayRenderer.dCam, near, far);
            int usedLevel = level;
            double[] p;
            final int coarse = src.getNumMipmapLevels() - 1;
            if (Double.isInfinite(searchRadiusVoxels) && coarse > level) {
                // Whole-ray search: locate the depth at the coarsest level (few, usually resident, tiles), then
                // descend towards the level BVV renders in steps of REFINE_LEVEL_STEP, each in a narrow window around
                // the previous peak: touches a handful of tiles per step instead of the whole ray at fine resolution
                p = BvvUtils.rayMaxima(ray[0], ray[1], src, tp, focalT, coarse, searchRadiusVoxels, deadlineNanos);
                usedLevel = coarse;
                while (p != null && usedLevel > level) {
                    final int next = Math.max(level, usedLevel - REFINE_LEVEL_STEP);
                    final double ratio = BvvUtils.voxelSize(src, tp, usedLevel) / BvvUtils.voxelSize(src, tp, next);
                    final double radius = Double.isNaN(ratio) ? BvvUtils.RAY_SEARCH_RADIUS_VOXELS_WIDE
                            : Math.clamp(2 * ratio, BvvUtils.RAY_SEARCH_RADIUS_VOXELS, 256);
                    final double[] refined = BvvUtils.rayMaxima(ray[0], ray[1], src, tp,
                            BvvUtils.rayParameter(ray, p), next, radius, deadlineNanos);
                    if (refined == null) break; // out of time (or empty): keep the best peak so far, at its own level
                    p = refined;
                    usedLevel = next;
                }
            } else {
                p = BvvUtils.rayMaxima(ray[0], ray[1], src, tp, focalT, level, searchRadiusVoxels, deadlineNanos);
            }
            if (p == null) continue;
            // Normalize by each source's own display range so a channel with larger raw values
            // (e.g. 16-bit vs 8-bit, or simply un-normalized contrast) doesn't always win the
            // comparison regardless of which channel is actually visible at the clicked point
            final ConverterSetup setup = (converterSetups != null) ? converterSetups.getConverterSetup(sac) : null;
            final double dispMin = (setup != null) ? setup.getDisplayRangeMin() : 0;
            final double dispMax = (setup != null) ? setup.getDisplayRangeMax() : 255;
            final double val = BvvUtils.peakValue(p, src, tp, usedLevel, dispMin, dispMax);
            if (val > bestVal) { bestVal = val; bestPeak = p; }
        }
        return (bestPeak == null) ? null : new double[]{bestPeak[0], bestPeak[1], bestPeak[2], bestVal};
    }

    @Override
    public float getDefaultMarkerSize() {
        // Clamped to getMaxThickness() as a safety net against extreme multiplier values
        // see OverlayRenderer#recolor/computeScreenData)
        return Math.min(renderingOptions.getMinThickness() * renderingOptions.getThicknessMultiplier(),
                renderingOptions.getMaxThickness());
    }

    @Override
    public Color getDefaultMarkerColor() {
        return SNTPrefs.deselectedPathColor();
    }

    @Override
    public int getCurrentTimepoint() {
        final VolumeViewerPanel p = getViewerPanel();
        return (p == null) ? 1 : p.state().getCurrentTimepoint() + 1;
    }

    @Override
    public void setCurrentTimepoint(final int timepoint) {
        final VolumeViewerPanel p = getViewerPanel();
        if (p != null) p.state().setCurrentTimepoint(Math.max(0, timepoint - 1));
    }

    @Override
    protected sc.fiji.snt.BookmarkManager createMarkerManager() {
        final sc.fiji.snt.BookmarkManager mm = new sc.fiji.snt.BookmarkManager(this);
        slabAnnotationsToggle = new JToggleButton("Slab Annotations");
        slabAnnotationsToggle.setToolTipText(
                "<html>Restrict marker rendering to the active slab.<br>"
                + "Markers outside the slab bounds are hidden.<br>"
                + "Only effective when Slab View is active.");
        slabAnnotationsToggle.setEnabled(false);
        slabAnnotationsToggle.addActionListener(e -> {
            renderingOptions.setClipAnnotationsToSlab(slabAnnotationsToggle.isSelected());
            syncOverlays();
        });
        mm.addViewerToolbarButton(slabAnnotationsToggle);
        return mm;
    }


    double[] getCal() { return cal; }

    /**
     * Overrides the voxel calibration (spacing and unit) for all loaded sources.
     * This is useful when the image metadata does not carry the correct spatial
     * calibration (e.g., ND2 files opened via SCIFIO/Bio-Formats where the unit
     * string is lost). The change takes effect immediately: the scale bar, distance
     * measurements, and slab-thickness controls will all use the new values.
     *
     * @param spacing voxel size in {x, y, z} order
     * @param unit    physical unit string (e.g. "µm")
     */
    @Override
    public void setCalibration(final double[] spacing, final String unit) {
        if (spacing == null || spacing.length < 2)
            throw new IllegalArgumentException("spacing must have at least 2 elements (x, y)");
        this.cal = new double[]{ spacing[0], spacing[1], spacing.length > 2 ? spacing[2] : 1.0 };
        this.calUnit = BoundingBox.sanitizedUnit(unit);
        if (bvvHandle != null) {
            for (final SourceAndConverter<?> sac : bvvHandle.getViewerPanel().state().getSources()) {
                Source<?> src = sac.getSpimSource();
                if (src instanceof TransformedSource<?> ts)
                    src = ts.getWrappedSource();
                if (src instanceof BigDataUtils.CalibratedSource<?> cs)
                    cs.setCalibration(cal, unit);
            }
            bvvHandle.getViewerPanel().requestRepaint();
        }
    }

    BvvHandle getBvvHandle() { return bvvHandle; }

    private JPanel unmixingPanel(final BvvMultiSource multi, final Object dataset) {
        final AbstractSpimData<?> spimData = (dataset instanceof AbstractSpimData<?> sd) ? sd : null;
        return unmixingCard.build(multi, dataset, new BvvUnmixEngine(this, multi, spimData));
    }



    /**
     * Sets whether paths are rendered as tapered frusta with per-node radii
     * ({@code true}) or as anti-aliased lines ({@code false}).
     * Line rendering is significantly faster for datasets with many paths.
     * Automatically invalidates the overlay cache and repaints.
     *
     * @param display {@code true} for frustum/radius rendering (default),
     *                {@code false} for fast line rendering
     */
    @Override
    public void setDisplayRadii(final boolean display) {
        renderingOptions.setDisplayRadii(display);
        if (pathOverlay != null) pathOverlay.overlayRenderer.invalidateCache();
        syncOverlays();
    }

    /**
     * Returns whether paths are currently rendered with per-node radii as
     * tapered frusta ({@code true}) or as simple lines ({@code false}).
     *
     * @return {@code true} if frustum/radius rendering is active
     */
    public boolean getDisplayRadii() {
        return renderingOptions.isDisplayRadii();
    }

    /**
     * Offsets all paths being rendered. This allows for 'dislodging' paths from their underlying signal without
     * altering their coordinates.
     * <p>
     * Rendering-only: stored purely in {@code renderingOptions.pathOffset} and read directly by
     * {@code OverlayRenderer#computeScreenData}. Does NOT touch {@code Path}/{@code Tree} state
     *
     * @param offsetX X offset (calibrated distance)
     * @param offsetY Y offset (calibrated distance)
     * @param offsetZ Z offset (calibrated distance)
     */
    @Override
    public void setPathOverlayOffset(final double offsetX, final double offsetY, final double offsetZ) {
        renderingOptions.pathOffset = (offsetX == 0 && offsetY == 0d && offsetZ == 0d) ? null : SNTPoint.of(offsetX, offsetY, offsetZ);
        // Offset is read fresh from renderingOptions on every computeScreenData() call, but the screen-data cache is
        // keyed off a structural fingerprint that doesn't change here; force a full recompute like in setDisplayRadii()
        if (pathOverlay != null) pathOverlay.overlayRenderer.invalidateCache();
        syncOverlays();
    }

    @Override
    protected boolean isPathRenderingEnabled() {
        return pathOverlay != null && pathOverlay.isRenderingEnable();
    }

    @Override
    protected void setPathRenderingEnabled(final boolean enabled) {
        if (pathOverlay != null) pathOverlay.disableRendering(!enabled);
    }

    /**
     * Displays the main tracing data from the associated SNT instance.
     * This method is only available for BVV instances that are tethered to an SNT instance.
     *
     * @throws IllegalArgumentException if this is a standalone viewer or no valid image data is available
     */
    @Override
    public void showLoadedData() {
        displayData(false);
    }


    /**
     * Displays the secondary tracing data from the associated SNT instance.
     * This method is only available for BVV instances that are tethered to an SNT instance.
     *
     * @throws IllegalArgumentException if this is a standalone viewer or no valid image data is available
     */
    @Override
    public void showSecondaryData() {
        displayData(true);
    }

    @Override
    public void hideSecondaryData() {
        if (secondaryLayerSource != null) {
            secondaryLayerSource.removeFromBvv();
            multiSources.remove(secondaryLayerSource);
            secondaryLayerSource = null;
        }
        updateSecondaryLayerIndicator();
    }

    @Override
    public void updateSecondaryLayerIndicator() {
        if (secondaryLayerIndicator == null) return;
        final boolean active = snt != null && snt.isTracingOnSecondaryImageActive();
        final Runnable update = () -> {
            secondaryLayerIndicator.setSelected(active);
        };
        if (SwingUtilities.isEventDispatchThread()) update.run(); else SwingUtilities.invokeLater(update);
    }

    /**
     * Lightweight alternative to {@link #syncPathManagerList()} for pure selection changes. Patches
     * color/thickness in place for already-rendered trees instead of rebuilding the Path Manager's
     * tree grouping and recomputing screen-space geometry for the whole scene. Does nothing if paths
     * haven't been rendered yet (e.g., before the first sync); The next {@link #syncPathManagerList()}
     * call renders and colors them correctly regardless.
     *
     * @throws IllegalArgumentException if this viewer is not tethered to a SNT instance
     */
    public void updateSelection() {
        if (snt == null)
            throw new IllegalArgumentException("This function is only available in snt-aware Bvv instances");
        if (pathOverlay != null) pathOverlay.recolor();
        refreshEditNodesOnSelectionChange();
    }

    /**
     * Resolves the physical unit string for the currently loaded volume.
     *
     * @return the physical unit. Checks (in order): {@code calUnit} field, first source's VoxelDimensions (same source
     * used by the scale bar renderer), and SNT spacing units. Returns {@link BoundingBox#UNSET_SPACING_UNIT} if unit is
     * unknown or unset.
     */
    @Override
    public String getPhysicalUnit() {
        if (calUnit != null && !calUnit.isBlank() && (!"pixel".equalsIgnoreCase(calUnit) && !BoundingBox.UNSET_SPACING_UNIT.equals(calUnit)))
            return calUnit;
        if (bvvHandle != null) {
            try {
                final var srcs = bvvHandle.getViewerPanel().state().getSources();
                if (!srcs.isEmpty()) {
                    final var vd = srcs.getFirst().getSpimSource().getVoxelDimensions();
                    if (vd != null && vd.unit() != null && !vd.unit().isBlank()
                            && !"pixel".equalsIgnoreCase(vd.unit()))
                        return BoundingBox.sanitizedUnit(vd.unit());
                }
            } catch (final Exception ignored) {
                // do nothing
            }
        }
        if (snt != null) {
            final String u = snt.getSpacingUnits();
            if (u != null && !u.isBlank() && !"pixel".equalsIgnoreCase(u))
                return BoundingBox.sanitizedUnit(u);
        }
        return BoundingBox.UNSET_SPACING_UNIT;
    }

    /**
     * Scene Controls card: 4-row layout.
     * <pre>
     * Row 1: Camera Depth   [slider %] [reset]
     * Row 2: Clipping       [range slider %] [reset]   (two thumbs = near + far)
     * Row 3: [Slab toggle]  [thickness spinner] [Z slider] [reset]
     * Row 4: [Reset] [Fit] | [Multibox] [Text] [ScaleBar] | [options]
     * </pre>
     * All percentage values are relative to the Z-extent of the first loaded volume.
     */
    private class CameraControls {

        private final Bvv bvvInstance;
        private final OverlayRenderer overlayRenderer;
        /**
         * Screen-space values at construction time, used by reset actions.
         */
        private final double[] initialCamParams;
        /**
         * Z depth of the initial volume in screen-space units.
         * Slider values (1-1000 integer ticks) map to 1-1000% of this.
         */
        private final double zExtent;

        // Row 1: camera depth slider
        private final JSlider dCamSlider;
        // Row 2: symmetric clipping range slider (low = near, high = far)
        private final JSlider nearSlider;
        private final JSlider farSlider;
        // Suppresses re-entrant slider updates
        private boolean updatingSliders = false;
        /**
         * Slab toggle; null when no calibration is available. Set by getToolbar().
         */
        private JToggleButton slabToggle = null;
        /** Slab Paths toggle; clips overlay rendering to slab Z range. Set by getToolbar(). */
        private JToggleButton slabPathsToggle = null;

        CameraControls(final Bvv bvvInstance, final OverlayRenderer overlayRenderer) {
            this.bvvInstance = bvvInstance;
            this.overlayRenderer = overlayRenderer;
            initialCamParams = new double[]{overlayRenderer.dCam, overlayRenderer.nearClip, overlayRenderer.farClip};
            zExtent = Math.max(1.0, initialCamParams[0] / BvvUtils.CAM_DISTANCE_SCALE);
            dCamSlider = new JSlider(1, 1000, pctToTick(toPct(initialCamParams[0])));
            final String caveat = "<br><i>% of the Z-extent of the initial volume.</i>";
            nearSlider = new JSlider(1, 1000, pctToTick(toPct(initialCamParams[1])));
            farSlider = new JSlider(1, 1000, pctToTick(toPct(initialCamParams[2])));
            dCamSlider.setToolTipText("<html>Camera depth. Increase if the volume appears cut off front-to-back." + caveat);
            nearSlider.setToolTipText("<html>Near clipping depth. Decrease to reveal structures close to the camera." + caveat);
            farSlider.setToolTipText("<html>Far clipping depth. Increase to reveal structures far from the camera." + caveat);
            dCamSlider.addChangeListener(e -> {
                if (!updatingSliders) updateCameraParameters();
            });
            // Enforce near <= far: when near is dragged past far, snap far to near and vice versa
            nearSlider.addChangeListener(e -> {
                if (!updatingSliders) {
                    if (nearSlider.getValue() > farSlider.getValue()) {
                        updatingSliders = true;
                        farSlider.setValue(nearSlider.getValue());
                        updatingSliders = false;
                    }
                    updateCameraParameters();
                }
            });
            farSlider.addChangeListener(e -> {
                if (!updatingSliders) {
                    if (farSlider.getValue() < nearSlider.getValue()) {
                        updatingSliders = true;
                        nearSlider.setValue(farSlider.getValue());
                        updatingSliders = false;
                    }
                    updateCameraParameters();
                }
            });
        }

        private double toPct(final double screenValue) {
            return Math.round((screenValue / zExtent) * 100.0 * 10.0) / 10.0;
        }

        private double toScreen(final double pct) {
            return (pct / 100.0) * zExtent;
        }

        private int pctToTick(final double pct) {
            return Math.clamp((int) Math.round(pct), 1, 1000);
        }

        private double tickToPct(final int tick) { return tick; }

        private void updateCameraParameters() {
            overlayRenderer.dCam = toScreen(tickToPct(dCamSlider.getValue()));
            overlayRenderer.nearClip = toScreen(tickToPct(nearSlider.getValue()));
            overlayRenderer.farClip = toScreen(tickToPct(farSlider.getValue()));
            bvvInstance.getViewerFrame().getViewerPanel().setCamParams(
                    overlayRenderer.dCam, overlayRenderer.nearClip, overlayRenderer.farClip);
            if (bvvInstance.annotationOverlay != null)
                bvvInstance.annotationOverlay.setCamParams(overlayRenderer.dCam, overlayRenderer.nearClip, overlayRenderer.farClip);
            if (bvvInstance.tracer != null && bvvInstance.tracer.tracingOverlay != null)
                bvvInstance.tracer.tracingOverlay.setCamParams(overlayRenderer.dCam, overlayRenderer.nearClip, overlayRenderer.farClip);
            bvvInstance.syncOverlays();
        }

        private void setSliderValues(final int dCamTick, final int nearTick, final int farTick) {
            updatingSliders = true;
            dCamSlider.setValue(dCamTick);
            nearSlider.setValue(nearTick);
            farSlider.setValue(farTick);
            updatingSliders = false;
            updateCameraParameters();
        }

        private double applyZCenter(final VolumeViewerPanel viewerPanel,
                                     final int depthAxis, final double zCenter) {
            final AffineTransform3D t = new AffineTransform3D();
            viewerPanel.state().getViewerTransform(t);
            // Read current scale from the transform column magnitude. Using a cached
            // screenScale from toolbar-build time would cause a zoom artifact if the
            // user has zoomed since the slab controls were first shown.
            final double currentScale = Math.sqrt(
                    t.get(0, 0) * t.get(0, 0) +
                            t.get(1, 0) * t.get(1, 0) +
                            t.get(2, 0) * t.get(2, 0));
            // Row 2 (viewer-depth)'s entry for the active depth axis can be +currentScale or
            // -currentScale depending on the handedness BVV picked for this canonical alignment
            // (e.g. "align ZY plane" may flip sign to keep the up-vector consistent). Read it
            // directly instead of assuming a sign, or the slab centers on the wrong side of the
            // volume (out of bounds) whenever that sign is negative
            final double signedDepthScale = t.get(2, depthAxis);
            t.set(-signedDepthScale * zCenter, 2, 3);
            viewerPanel.state().setViewerTransform(t);
            viewerPanel.requestRepaint();
            return currentScale;
        }

        private void applySlab(final VolumeViewerPanel viewerPanel, final int depthAxis,
                               final double zCenter, final double thickness) {
            final double currentScale = applyZCenter(viewerPanel, depthAxis, zCenter);
            // Convert thickness (physical units, along whichever axis is currently depth) directly
            // to screen-space via the SAME world-to-screen scale just used above for zCenter. This
            // is correct for any of the three canonical planes
            final double halfThicknessScreen = currentScale * (thickness / 2.0);
            final int tick = pctToTick(toPct(halfThicknessScreen));
            setSliderValues(dCamSlider.getValue(), tick, tick);
        }

        // Notes on Resetting view:
        // - InitializeViewerState.initTransform() is incompatible with BVV's perspective
        //   projection: it computes a 2D orthographic screen-space transform, but BVV renders
        //   in 3D perspective. The method DOES NOT WORK: tried with frame dimensions, canvas dimensions,
        //   ViewerState snapshots + different timing strategies (invokeLater, ComponentListener,
        //   renderTransformListeners): All attempts produce tx~0.5, ty~0.5 regardless
        // - SimilarityTransformAnimator adds cX/cY to the translation at each interpolation step,
        //   meaning the target transform must NOT already include the screen center offset. Passing
        //   cX=cY=0 lets the animator use the target translation as-is
        // - The approach below works: computes the reset transform directly from image physical
        //   geometry: scale = min(canvasW/physW, canvasH/physH), with translation set to center
        //   the image in the display
        private Action resetViewAction() {
            return new AbstractAction("Reset", IconFactory.menuIcon(IconFactory.GLYPH.BROOM)) {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    final VolumeViewerPanel viewerPanel = bvvInstance.currentBvv.getViewer();
                    final AffineTransform3D current = new AffineTransform3D();
                    viewerPanel.state().getViewerTransform(current);
                    final int cw = viewerPanel.getDisplay().getWidth();
                    final int ch = viewerPanel.getDisplay().getHeight();
                    final AffineTransform3D target;
                    if (cal != null && dims != null && cw > 0 && ch > 0) {
                        final double px = cal[0] > 0 ? cal[0] : 1, py = cal[1] > 0 ? cal[1] : 1, pz = cal[2] > 0 ? cal[2] : 1;
                        final double physW = dims[0] * px, physH = dims[1] * py, physZ = dims[2] * pz;
                        final double scale = Math.min(cw / physW, ch / physH);
                        target = new AffineTransform3D();
                        target.set(scale, 0, 0);
                        target.set(scale, 1, 1);
                        target.set(scale, 2, 2);
                        target.set(cw / 2.0 - scale * (origin()[0] + physW / 2.0), 0, 3);
                        target.set(ch / 2.0 - scale * (origin()[1] + physH / 2.0), 1, 3);
                        target.set(-scale * (origin()[2] + physZ / 2.0), 2, 3);
                        SNTUtils.log("BVV reset: scale=" + scale + " target=" + target);
                    } else {
                        target = new AffineTransform3D();
                    }
                    viewerPanel.setTransformAnimator(new SimilarityTransformAnimator(current, target, 0, 0, 200));
                    SwingUtilities.invokeLater(() -> {
                        setSliderValues(
                                pctToTick(toPct(initialCamParams[0])),
                                pctToTick(toPct(initialCamParams[1])),
                                pctToTick(toPct(initialCamParams[2])));
                        // Deactivate slab mode if active
                        if (slabToggle != null && slabToggle.isSelected())
                            slabToggle.doClick();
                    });
                    showViewerMessage("View reset");
                }
            };
        }

        // Main toolbar
        public JComponent getToolbar(final BvvActions bvvActions) {

            // Reset actions
            final JButton dCamReset = GuiUtils.Buttons.undo(new AbstractAction() {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    setSliderValues(pctToTick(toPct(initialCamParams[0])),
                            nearSlider.getValue(), farSlider.getValue());
                }
            });
            dCamReset.setToolTipText("Reset camera depth");
            final JButton nearReset = GuiUtils.Buttons.undo(new AbstractAction() {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    setSliderValues(dCamSlider.getValue(),
                            pctToTick(toPct(initialCamParams[1])), farSlider.getValue());
                }
            });
            nearReset.setToolTipText("Reset near clipping");
            final JButton farReset = GuiUtils.Buttons.undo(new AbstractAction() {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    setSliderValues(dCamSlider.getValue(), nearSlider.getValue(),
                            pctToTick(toPct(initialCamParams[2])));
                }
            });
            farReset.setToolTipText("Reset far clipping");


            final JPanel main = new JPanel(new GridBagLayout());
            final GridBagConstraints c = new GridBagConstraints();
            c.gridx = 0;
            c.gridwidth = 1;
            GuiUtils.addSeparator(main, "Camera:", false, c);
            // Camera rows
            final int[] row = {1};
            for (final Object[] r : new Object[][]{
                    {"Depth (%)", dCamSlider, dCamReset},
                    {"Near clipping (%)", nearSlider, nearReset},
                    {"Far clipping (%)", farSlider, farReset}}) {
                c.gridy = row[0]++;
                c.gridx = 0;
                c.gridwidth = 1;
                c.fill = GridBagConstraints.NONE;
                c.weightx = 0;
                c.anchor = GridBagConstraints.EAST;
                main.add(new JLabel((String) r[0]), c);
                // col2 intentionally empty
                c.gridx = 2;
                c.fill = GridBagConstraints.HORIZONTAL;
                c.weightx = 1.0;
                c.anchor = GridBagConstraints.CENTER;
                main.add((JSlider) r[1], c);
                c.gridx = 4;
                c.fill = GridBagConstraints.NONE;
                c.weightx = 0;
                c.anchor = GridBagConstraints.WEST;
                main.add(new JLabel(""), c);
                c.gridx = 5;
                c.anchor = GridBagConstraints.WEST;
                main.add((JButton) r[2], c);
            }

            // Slab rows (only when calibrated)
            if (cal != null && dims != null
                    && dims[0] > 0 && dims[1] > 0 && dims[2] > 0
                    && cal[0] > 0 && cal[1] > 0 && cal[2] > 0) {
                final String unit = bvvInstance.getPhysicalUnit();

                /**
                 * Tracks which world axis (0=X, 1=Y, 2=Z) is currently aligned with viewer-depth, and
                 * the step/extent/tick-count derived from THAT axis's own calibration. This lets the
                 * slab controls work correctly in any of the three canonical views (XY, XZ, ZY),
                 * rather than assuming viewer-depth is always world Z
                 */
                final class SlabAxis {
                    int axis;
                    double step;
                    double org; // world position of the first slice along this axis
                    double phys;
                    int nSlices;
                    double defThick;
                    SlabAxis(final int axis) { set(axis); }
                    void set(final int axis) {
                        this.axis = axis;
                        this.step = cal[axis];
                        this.org = origin()[axis];
                        this.phys = dims[axis] * cal[axis];
                        this.nSlices = Math.max(1, (int) Math.round(phys / step));
                        this.defThick = Math.max(step * 5, phys * 0.05);
                    }
                }
                final SlabAxis slabAxis = new SlabAxis(2); // default view: Z is the depth axis

                final JSpinner thickSpinner = GuiUtils.Fields.doubleSpinner(
                        slabAxis.defThick, slabAxis.step, slabAxis.phys, slabAxis.step, 1, true);
                thickSpinner.setToolTipText("<html>Thickness of the visible slab (" + unit + ").<br>"
                        + "Controls near/far clipping symmetrically around the current position.");
                thickSpinner.setEnabled(false);

                final JButton thickSpinnerReset = GuiUtils.Buttons.undo(new AbstractAction() {
                    @Override
                    public void actionPerformed(final java.awt.event.ActionEvent e) {
                        thickSpinner.setValue(slabAxis.defThick);
                    }
                });
                thickSpinnerReset.setToolTipText("Reset thickness to default");

                final JSlider posSlider = new JSlider(0, slabAxis.nSlices, slabAxis.nSlices / 2);
                posSlider.setToolTipText("<html>Slab position. Drag to move the slab through the volume.");
                posSlider.setEnabled(false);

                final JButton posSliderReset = GuiUtils.Buttons.undo(new AbstractAction() {
                    @Override
                    public void actionPerformed(final java.awt.event.ActionEvent e) {
                        posSlider.setValue(slabAxis.nSlices / 2);
                    }
                });
                posSliderReset.setToolTipText("Reset position to mid-volume");

                // Position readout is an editable spinner kept in sync with posSlider
                final JSpinner posValue = GuiUtils.Fields.doubleSpinner(
                        slabAxis.org + (slabAxis.nSlices / 2) * slabAxis.step, slabAxis.org,
                        slabAxis.org + slabAxis.nSlices * slabAxis.step, slabAxis.step, 1);
                final boolean[] syncingPos = {false};
                posSlider.addChangeListener(ev -> {
                    if (syncingPos[0]) return;
                    syncingPos[0] = true;
                    posValue.setValue(slabAxis.org + posSlider.getValue() * slabAxis.step);
                    syncingPos[0] = false;
                });
                posValue.addChangeListener(ev -> {
                    if (syncingPos[0]) return;
                    syncingPos[0] = true;
                    final double v = ((Number) posValue.getValue()).doubleValue();
                    posSlider.setValue((int) Math.round((v - slabAxis.org) / slabAxis.step));
                    posValue.setValue(slabAxis.org + posSlider.getValue() * slabAxis.step);
                    syncingPos[0] = false;
                });

                final int[] savedClip = {nearSlider.getValue(), farSlider.getValue()};
                final boolean[] slabOn = {false};
                // Guards posSlider.setValue() calls that are programmatic (not from the user
                // dragging the slider), so slabListener does not fire a second applySlab().
                final boolean[] updatingSlab = {false};
                // Slab Paths defaults to following Slab View (activated whenever Slab View is turned
                // on) until the user manually toggles Slab Paths themselves, at which point it decouples
                final boolean[] slabPathsUserOverride = {false};

                final VolumeViewerPanel viewerPanel = bvvInstance.currentBvv.getViewer();

                // Detects which world axis (0=X, 1=Y, 2=Z) is currently aligned with viewer-depth (row 2 of the
                // viewer transform), or -1 if the view is not axis-aligned to any of the three canonical planes
                // (free/oblique rotation). Exactly one column of row 2  should account for the full scale, with
                // the other two near 0; anything else means no single world axis cleanly maps to viewer-depth
                final java.util.function.ToIntFunction<AffineTransform3D> detectDepthAxis = Bvv::canonicalDepthAxis;

                // Reconfigures the slider/spinner ranges for slabAxis's (possibly just-changed) axis,
                // clamping/replacing the thickness if it no longer fits, then recenters on the current
                // viewer position and reapplies the slab. Shared by slab activation and by the
                // axis-change handler in slabAlignmentGuard below, so both behave identically
                final Runnable reconfigureAndApplySlab = () -> {
                    updatingSlab[0] = true;
                    posSlider.setMaximum(slabAxis.nSlices);
                    final SpinnerNumberModel posModel = (SpinnerNumberModel) posValue.getModel();
                    posModel.setMinimum(slabAxis.org);
                    posModel.setMaximum(slabAxis.org + slabAxis.nSlices * slabAxis.step);
                    posModel.setStepSize(slabAxis.step);
                    final SpinnerNumberModel thickModel = (SpinnerNumberModel) thickSpinner.getModel();
                    thickModel.setMinimum(slabAxis.step);
                    thickModel.setMaximum(slabAxis.phys);
                    thickModel.setStepSize(slabAxis.step);
                    final double curThick = ((Number) thickSpinner.getValue()).doubleValue();
                    if (curThick > slabAxis.phys || curThick < slabAxis.step) {
                        thickSpinner.setValue(slabAxis.defThick);
                    }
                    // Sync position slider to current viewer position, so the view does not jump
                    // (e.g. when the user is zoomed in). See applyZCenter(): t[2,3] = -signedDepthScale
                    // * worldPos, where signedDepthScale = t(2, slabAxis.axis)
                    final AffineTransform3D cur = new AffineTransform3D();
                    viewerPanel.state().getViewerTransform(cur);
                    final double curSignedDepthScale = cur.get(2, slabAxis.axis);
                    if (curSignedDepthScale != 0) {
                        final int sliderPos = (int) Math.round(
                                (-cur.get(2, 3) / curSignedDepthScale - slabAxis.org) / slabAxis.step);
                        posSlider.setValue(Math.max(0, Math.min(slabAxis.nSlices, sliderPos)));
                    }
                    updatingSlab[0] = false;
                    final double zCenter = slabAxis.org + posSlider.getValue() * slabAxis.step;
                    final double halfThick = ((Number) thickSpinner.getValue()).doubleValue() / 2.0;
                    applySlab(viewerPanel, slabAxis.axis, zCenter, halfThick * 2.0);
                    renderingOptions.setSlabZBounds(zCenter - halfThick, zCenter + halfThick);
                };

                // Slab math (posSlider/thickSpinner's range, and applyZCenter's translation) is calibrated to whichever
                // axis slabAxis currently tracks, and reconfiguring that (recentering/resizing via the position slider
                // and thickness spinner) only makes sense while the view is aligned to one of the three canonical
                // planes (XY/XZ/ZY). But the ALREADY-APPLIED clip (translation + near/far) keeps making visual sense
                // for a range of orientations around that canonical view as long as some part of the volume's bounding
                // box still falls within the active clip window. SoslabStillVisible checks that geometrically: it
                // projects the volume's 8 bounding-box corners through the CURRENT (possibly oblique) transform's depth
                // row and compares against the active half-thickness (screen-space, same units as
                // overlayRenderer.nearClip/farClip). Slab is only auto-disabled once the bounding box has rotated/panned
                // entirely outside that window, i.e. rendering has actually broken (nothing from the volume would show)
                final java.util.function.Predicate<AffineTransform3D> slabStillVisible = t -> {
                    final double half = overlayRenderer.nearClip; // == farClip; both set equal by applySlab()
                    final double[] org = origin(); // once per call: this runs on every rendered frame
                    double minDepth = Double.POSITIVE_INFINITY, maxDepth = Double.NEGATIVE_INFINITY;
                    for (int cx = 0; cx <= 1; cx++) {
                        final double x = org[0] + cx * dims[0] * cal[0];
                        for (int cy = 0; cy <= 1; cy++) {
                            final double y = org[1] + cy * dims[1] * cal[1];
                            for (int cz = 0; cz <= 1; cz++) {
                                final double z = org[2] + cz * dims[2] * cal[2];
                                final double depth = t.get(2, 0) * x + t.get(2, 1) * y + t.get(2, 2) * z + t.get(2, 3);
                                if (depth < minDepth) minDepth = depth;
                                if (depth > maxDepth) maxDepth = depth;
                            }
                        }
                    }
                    return maxDepth >= -half && minDepth <= half;
                };
                final bdv.viewer.TransformListener<AffineTransform3D> slabAlignmentGuard = t -> {
                    if (!slabOn[0]) return;
                    final int axis = detectDepthAxis.applyAsInt(t);
                    if (axis >= 0 && axis != slabAxis.axis) {
                        SwingUtilities.invokeLater(() -> {
                            if (!slabOn[0]) return; // may have been turned off while this was queued
                            slabAxis.set(axis);
                            reconfigureAndApplySlab.run();
                            overlayRenderer.invalidateCache();
                            bvvInstance.repaint();
                            syncOverlays();
                        });
                        return;
                    }
                    if (!slabStillVisible.test(t)) {
                        SwingUtilities.invokeLater(() -> {
                            if (slabOn[0] && slabToggle.isSelected()) {
                                slabToggle.doClick();
                                new GuiUtils(getViewerFrame()).error("Slab View disabled: current view no longer intersects the active slab.");
                            }
                        });
                    }
                };
                viewerPanel.renderTransformListeners().add(slabAlignmentGuard);

                // Re-sync posSlider to actual viewer position on mouse press. The viewer transform can drift
                // (e.g. scroll-wheel zoom/pan) while slab is on, causing the slider to be out-of-date. Reading
                // the transform when the user first touches the slider keeps them in sync with a one-time snap
                posSlider.addMouseListener(new java.awt.event.MouseAdapter() {
                    @Override
                    public void mousePressed(final java.awt.event.MouseEvent e) {
                        if (!slabOn[0]) return;
                        final AffineTransform3D t = new AffineTransform3D();
                        viewerPanel.state().getViewerTransform(t);
                        final double signedDepthScale = t.get(2, slabAxis.axis);
                        if (signedDepthScale == 0) return;
                        final double zCenter = -t.get(2, 3) / signedDepthScale;
                        final int tick = Math.max(0, Math.min(slabAxis.nSlices,
                                (int) Math.round((zCenter - slabAxis.org) / slabAxis.step)));
                        if (tick != posSlider.getValue()) {
                            posSlider.setValue(tick);
                        }
                    }
                });

                // "Thickness" label + spinner share col3, label WEST, spinner CENTER
                final JPanel thickPanel = new JPanel(new java.awt.BorderLayout(4, 0));
                thickPanel.setOpaque(false);
                // "Position" label + slider + value all share col3
                final JPanel posPanel = new JPanel(new java.awt.BorderLayout(4, 0));
                posPanel.setOpaque(false);

                slabToggle = new JToggleButton("Slab View"); // assign to field so resetViewAction can deactivate it
                //GuiUtils.Buttons.applyToolbarProps(slabToggle);
                slabToggle.setToolTipText("<html>Enable slab mode.<br>"
                        + "Restricts the visible scene to a thin slab at the selected position.<br>"
                        + "Works only in one the three canonical views (XY/XZ/ZY).<br>"
                        + "Disables manual near/far clipping while active.");

                c.gridy = row[0]++;
                c.gridx = 0; // reset: left over from the Camera loop's last column
                c.gridwidth = 1;
                GuiUtils.addSeparator(main, "Slab:", true, c);
                c.gridy++;

                // Row4: Col1=toggle  Col2=empty  Col3=[Thickness|spinner](fill)  Col5-6=unit
                c.gridy = row[0]++;
                c.gridx = 0;
                c.gridwidth = 1;
                c.fill = GridBagConstraints.NONE;
                c.weightx = 0;
                c.anchor = GridBagConstraints.EAST;
                main.add(slabToggle, c);

                final JLabel thickLabel = new JLabel("    Thickness", JLabel.RIGHT);
                final JLabel posLabel = new JLabel("   Position ", JLabel.RIGHT);
                thickLabel.setToolTipText("Slab thickness, in calibrated units");
                posLabel.setToolTipText("Slab position, in calibrated units");

                // Force both labels to the same preferred width so spinners/sliders left-align.
                GuiUtils.ensureSameWidth(thickLabel, posLabel);
                thickPanel.add(thickLabel, java.awt.BorderLayout.WEST);
                thickPanel.add(thickSpinner, java.awt.BorderLayout.CENTER);
                c.gridx = 2;
                c.fill = GridBagConstraints.HORIZONTAL;
                c.weightx = 1.0;
                c.anchor = GridBagConstraints.CENTER;
                main.add(thickPanel, c);
                c.gridx = 4;
                c.gridwidth = 2;
                c.fill = GridBagConstraints.NONE;
                c.weightx = 0;
                c.anchor = GridBagConstraints.WEST;
                main.add(thickSpinnerReset, c);
                c.gridwidth = 1;

                // Row5: Col1=[Slab Paths]  Col2=empty  Col3=[Position|slider|value](fill)  Col5-6=reset
                c.gridy = row[0]++;

                slabPathsToggle = new JToggleButton("Slab Paths");
                slabPathsToggle.setToolTipText("<html>Restrict annotation rendering to the active slab.<br>"
                        + "Paths outside the slab bounds are hidden, improving performance on large datasets.<br>"
                        + "Only effective when Slab View is active.");
                slabPathsToggle.setEnabled(false); // enabled only when slab is active
                c.gridx = 0;
                c.gridwidth = 1;
                c.fill = GridBagConstraints.NONE;
                c.weightx = 0;
                c.anchor = GridBagConstraints.EAST;
                GuiUtils.ensureSameWidth(slabToggle, slabPathsToggle);
                main.add(slabPathsToggle, c);

                posPanel.add(posLabel, java.awt.BorderLayout.WEST);
                posPanel.add(posSlider, java.awt.BorderLayout.CENTER);
                posPanel.add(posValue, java.awt.BorderLayout.EAST);
                c.gridx = 2;
                c.fill = GridBagConstraints.HORIZONTAL;
                c.weightx = 1.0;
                c.anchor = GridBagConstraints.CENTER;
                main.add(posPanel, c);
                c.gridx = 4;
                c.gridwidth = 2;
                c.fill = GridBagConstraints.NONE;
                c.weightx = 0;
                c.anchor = GridBagConstraints.WEST;
                main.add(posSliderReset, c);
                c.gridwidth = 1;

                slabToggle.addActionListener(ev -> {
                    slabOn[0] = slabToggle.isSelected();
                    GuiUtils.enableComponents(thickPanel, slabOn[0]);
                    GuiUtils.enableComponents(posPanel, slabOn[0]);
                    posValue.setEnabled(slabOn[0]);
                    nearSlider.setEnabled(!slabOn[0]);
                    farSlider.setEnabled(!slabOn[0]);
                    if (slabOn[0]) {
                        // Track whichever axis the view is aligned to right now (may not be Z: the
                        // user could already be in an XZ/ZY view when activating slab)
                        final AffineTransform3D cur0 = new AffineTransform3D();
                        viewerPanel.state().getViewerTransform(cur0);
                        final int axis0 = detectDepthAxis.applyAsInt(cur0);
                        if (axis0 < 0) {
                            // Not axis-aligned: nothing sensible to activate against. Undo the toggle.
                            slabOn[0] = false;
                            slabToggle.setSelected(false);
                            GuiUtils.enableComponents(thickPanel, false);
                            GuiUtils.enableComponents(posPanel, false);
                            nearSlider.setEnabled(true);
                            farSlider.setEnabled(true);
                            // Only the *starting* orientation needs to be canonical, to give slabAxis an initial axis
                            // to key off of. Once active, the view can be freely rotated (slabAlignmentGuard tracks
                            // axis changes and only disables slab if the volume genuinely rotates out of the clip window)
                            new GuiUtils(getViewerFrame()).error("Slab View needs a canonical starting plane " +
                                    "(XY/XZ/ZY). Align the view, then activate it; you can rotate freely afterwards.");
                            return;
                        }
                        savedClip[0] = nearSlider.getValue();
                        savedClip[1] = farSlider.getValue();
                        slabAxis.set(axis0);
                        reconfigureAndApplySlab.run();
                        slabPathsToggle.setEnabled(true);
                        // Slab Paths defaults to activating alongside Slab View (synced) unless the user has
                        // manually toggled Slab Paths before (decoupled)
                        if (!slabPathsUserOverride[0]) {
                            slabPathsToggle.setSelected(true);
                        }
                        // renderingOptions.isClipPathsToSlab() is the actual effective flag and was forced false
                        // on deactivation since it's meaningless while there's no active slab. Re-sync it here to
                        // whatever the toggle currently shows, or re-activating slab would silently render all paths
                        // (front and back) despite Slab Paths still looking selected
                        renderingOptions.setClipPathsToSlab(slabPathsToggle.isSelected());
                        if (sceneOverlay != null) sceneOverlay.showSlabPlanes = true;
                        if (slabAnnotationsToggle != null) slabAnnotationsToggle.setEnabled(true);
                    } else {
                        setSliderValues(dCamSlider.getValue(), savedClip[0], savedClip[1]);
                        // Do not re-center Z on deactivation, leave the view where it is
                        renderingOptions.clearSlabZBounds();
                        if (sceneOverlay != null) sceneOverlay.showSlabPlanes = false;
                        // Disable Slab Paths + Slab Annotations when slab is turned off
                        slabPathsToggle.setEnabled(false);
                        if (slabAnnotationsToggle != null) {
                            slabAnnotationsToggle.setSelected(false);
                            slabAnnotationsToggle.setEnabled(false);
                        }
                        renderingOptions.setClipPathsToSlab(false);
                        renderingOptions.setClipAnnotationsToSlab(false);
                    }
                    overlayRenderer.invalidateCache();
                    syncOverlays();
                });

                final javax.swing.event.ChangeListener slabListener = ev -> {
                    if (slabOn[0] && !updatingSlab[0]) {
                        final double zCenter = slabAxis.org + posSlider.getValue() * slabAxis.step;
                        final double halfThick = ((Number) thickSpinner.getValue()).doubleValue() / 2.0;
                        applySlab(viewerPanel, slabAxis.axis, zCenter, halfThick * 2.0);
                        renderingOptions.setSlabZBounds(zCenter - halfThick, zCenter + halfThick);
                        overlayRenderer.invalidateCache();
                        bvvInstance.repaint(); // refresh slab plane overlays
                        syncOverlays();
                        // a pure near/far/dCam change (no viewer-transform change) isn't always enough to make
                        // BVV re-invoke the AWT overlay paint callback (see Bvv#repaint()'s own "not overlays"
                        // caveat); force it explicitly here so Slab Paths recomputes its visible extent on
                        // every thickness/position tick,  not just when the Slab View toggle itself is flipped
                        viewerPanel.getDisplay().getComponent().repaint();
                    }
                };
                posSlider.addChangeListener(slabListener);
                thickSpinner.addChangeListener(slabListener);

                slabPathsToggle.addActionListener(ev -> {
                    slabPathsUserOverride[0] = true; // user acted on it directly: decouple from Slab View's default
                    final boolean clip = slabPathsToggle.isSelected();
                    renderingOptions.setClipPathsToSlab(clip);
                    overlayRenderer.invalidateCache();
                    syncOverlays();
                });

                // Expose the slab controls to the public Bvv API (setSlab()/clearSlab()), so that scripted
                // and interactive changes go through the same code path and the toolbar never gets out of sync
                bvvInstance.slabUi = new SlabUi() {
                    @Override
                    public void set(final double center, final double thickness) {
                        if (!slabOn[0]) slabToggle.doClick(); // activates and syncs position with the view
                        if (!slabOn[0]) return;
                        thickSpinner.setValue(Math.max(slabAxis.step, Math.min(slabAxis.phys, thickness)));
                        if (!Double.isNaN(center)) {
                            posSlider.setValue(Math.max(0, Math.min(slabAxis.nSlices,
                                    (int) Math.round((center - slabAxis.org) / slabAxis.step))));
                        }
                        slabListener.stateChanged(null); // in case neither value changed
                    }

                    @Override
                    public void clear() {
                        if (slabOn[0]) slabToggle.doClick();
                    }
                };

                GuiUtils.enableComponents(thickPanel, false); // slab disabled by default
                GuiUtils.enableComponents(posPanel, false); // slab disabled at by default
            }

            // Icon toolbar spans all 6 columns
            final JToolBar iconBar = buildSceneControlToolbar(bvvActions);
            c.gridx = 0;
            c.gridy = row[0];
            c.gridwidth = 6;
            c.fill = GridBagConstraints.HORIZONTAL;
            c.weightx = 1.0;
            c.anchor = GridBagConstraints.CENTER;
            final int spacer = iconBar.getPreferredSize().height / 2;
            c.insets = new Insets(spacer, 0, spacer / 4, 0);
            main.add(iconBar, c);

            return main;
        }

        /** Builds the icon toolbar row (reset/fit/align-plane buttons/overlay toggles/options). */
        private JToolBar buildSceneControlToolbar(final BvvActions bvvActions) {
            final JToolBar bar = bvvInstance.buildBaseSceneControlToolbar();
            // Prepend reset button before the fit button
            bar.add(GuiUtils.Buttons.toolbarButton(resetViewAction(),
                    "Reset view to startup state"), 0);
            // Append BVV-specific scene overlays
            final JToggleButton crosshairToggle = GuiUtils.Buttons.toolbarToggleButton(
                    BvvActions.overlayToggleAction("Crosshair", true, show -> {
                        if (sceneOverlay != null) { sceneOverlay.showCrosshair = show; bvvInstance.repaint(); }
                    }),
                    "Show/hide center crosshair (focal anchor for double-click navigation)",
                    IconFactory.GLYPH.CROSSHAIR, IconFactory.GLYPH.CROSSHAIR);
            crosshairToggle.setSelected(true);
            bar.add(crosshairToggle);
            bar.add(axesButton());
            return bvvInstance.finishSceneControlToolbar(bar, optionsMenu(bvvActions));
        }

        private JButton axesButton() {
            final JPopupMenu menu = new JPopupMenu();
            final JButton button = GuiUtils.Buttons.OptionsButton(IconFactory.GLYPH.CUBE, 1f, menu);
            final JCheckBoxMenuItem axesItem = new JCheckBoxMenuItem(
                    BvvActions.overlayToggleAction("Axes", false, show -> {
                        if (sceneOverlay != null) { sceneOverlay.showAxes = show; bvvInstance.repaint(); }
                    }));
            axesItem.setToolTipText("Show/hide coordinate axes at the volume origin. X: Red; Y: Green; Z: Blue");
            axesItem.setSelected(false);
            menu.add(axesItem);
            final JCheckBoxMenuItem boxItem = new JCheckBoxMenuItem(
                    BvvActions.overlayToggleAction("Volume Box", false, show -> {
                        if (sceneOverlay != null) { sceneOverlay.showBox = show; bvvInstance.repaint(); }
                    }));
            boxItem.setToolTipText("Show/hide bounding box around all loaded volumes");
            boxItem.setSelected(false);
            menu.add(boxItem);
            return button;
        }

        private JPopupMenu optionsMenu(final BvvActions actions) {
            final JPopupMenu menu = new JPopupMenu();
            final SNTPrefs prefs = (bvvInstance.snt != null) ? bvvInstance.snt.getPrefs() : null;

            GuiUtils.MenuItems.addSeparator(menu, "Render Quality & Performance:");

            // maxAllowedStepInVoxels: takes effect immediately
            final JMenuItem stepItem = new JMenuItem("Ray-Marching Step...", IconFactory.menuIcon(IconFactory.GLYPH.STAIRS));
            stepItem.setToolTipText("<html>Ray-marching step size in voxels (range: "
                    + SNTPrefs.BVV_MIN_MAX_STEP + " - " + SNTPrefs.BVV_MAX_MAX_STEP + ").<br>"
                    + "Smaller = higher quality, slower. Larger = faster, lower quality");
            stepItem.addActionListener(e -> {
                final double curStep = SNTPrefs.getBvvMaxStep();
                final String msg = String.format("<html>Maximum ray-marching step (in voxels of the finest resolution level) used when rendering the<br>"
                                + "volume. Lower values sample the data more densely: thin structures are rendered more<br>"
                                + "faithfully, but each frame takes longer. Larger values render faster but may skip thin neurites.<br>"
                                + "<b>Default is %.1f voxel(s). Currently, this setting is %s%.1f voxel(s).",
                        BvvUtils.DEFAULT_MAX_STEP_IN_VOXELS,
                        (BvvUtils.DEFAULT_MAX_STEP_IN_VOXELS == curStep) ? "also " : "",
                        curStep);
                final Double step = new GuiUtils(getViewerFrame()).getDouble(msg,
                        "Ray-Marching Step", curStep,
                        SNTPrefs.BVV_MIN_MAX_STEP, SNTPrefs.BVV_MAX_MAX_STEP, " vox");
                if (step == null || step.isNaN()) return;
                bvvInstance.getViewerFrame().getViewerPanel().setMaxAllowedStepInVoxels(step);
                SNTPrefs.setBvvMaxStep(step);
                bvvInstance.getViewerFrame().getViewerPanel().requestRepaint();
            });
            menu.add(stepItem);

            // Render quality preset: set in SNT's Preferences (render size cannot change once a window exists)
            final BvvUtils.RenderQuality quality = BvvUtils.getRenderQuality();
            final javax.swing.JMenuItem qualityItem = new javax.swing.JMenuItem("Quality: " + quality.label + "...");
            IconFactory.assignIcon(qualityItem, IconFactory.GLYPH.GAUGE);
            qualityItem.setToolTipText("<html>" + quality.description
                    + "<br>Set in SNT's Preferences. Requires a restart.");
            qualityItem.addActionListener(e -> runSNTPrefs());
            qualityItem.setEnabled(prefs != null); // PrefsCmd requires a running SNT instance
            menu.add(qualityItem);
            // GPU tile cache budget: set in SNT's Preferences (cannot change once a window exists)
            final int prefMB = BvvUtils.getCachePrefMB();
            final javax.swing.JMenuItem cacheItem = new javax.swing.JMenuItem("Tile cache: "
                    + (prefMB > 0 ? Math.min(prefMB, BvvUtils.maxCacheMB()) + " MB..." : "Auto..."));
            IconFactory.assignIcon(cacheItem, IconFactory.GLYPH.MICROCHIP);
            cacheItem.setToolTipText("<html>Maximum GPU memory BVV may use to cache volume tiles of pyramidal data"
                    + "<br>Set in SNT's Preferences. Requires a restart.");
            cacheItem.addActionListener(e -> runSNTPrefs());
            cacheItem.setEnabled(prefs != null);
            menu.add(cacheItem);

            bvvInstance.addSharedSceneOptions(menu, actions);
            return menu;
        }

        private void runSNTPrefs() {
            if (SNTUtils.getContext() != null && SNTUtils.getContext()
                    .getService(org.scijava.command.CommandService.class) != null) {
                SNTUtils.getContext().getService(org.scijava.command.CommandService.class)
                        .run(sc.fiji.snt.gui.cmds.PrefsCmd.class, true);
            } else {
                new GuiUtils(getViewerFrame()).error("Could not open SNT Settings dialog.");
            }
        }
    }

    private class Tracer extends AbstractTracer {

        // Click-highlight annotation overlay: distinct from the outer Bvv#annotationOverlay field
        // (that one is for user-placed markers/bookmarks); this one is dedicated to the transient
        // "just clicked here" highlight shown while tracing.
        private AnnotationOverlay tracingOverlay;

        Tracer(final SNT snt) {
            super(snt);
        }

        /**
         * Ray-max click resolution: casts a ray through the clicked screen point and returns the
         * world-space location of the intensity peak along it, falling back to the focal-plane
         * intersection if the ray misses (see {@link #getClickedPosition(MouseEvent)}).
         */
        @Override
        protected double[] resolveClickWorldPosition(final MouseEvent e) {
            return getClickedPosition(e);
        }

        /**
         * Re-derives the pixel data, calibration, and channel/frame that A* search and path metadata should use, from
         * whichever source is currently "active" in BVV's own Sources panel
         * ({@link bdv.viewer.ViewerState#getCurrentSource()}) and BVV's current timepoint.
         * <p>
         * If the current source can't be resolved for any reason (should not normally happen), this leaves whatever
         * image data/channel/frame SNT already had.
         */
        @Override
        protected void syncChannelFromActiveSource() {
            if (snt == null) return;
            final VolumeViewerPanel vp = getViewerPanel();
            if (vp == null) return;
            try {
                final SourceAndConverter<?> current = vp.state().getCurrentSource();
                if (current == null) return;
                final int timepoint = vp.state().getCurrentTimepoint();
                final var spimSource = current.getSpimSource();
                final var rai = spimSource.getSource(timepoint, 0); // level 0: full resolution
                final var vd = spimSource.getVoxelDimensions();
                snt.setImageMetadata((int) rai.dimension(0), (int) rai.dimension(1),
                        rai.numDimensions() > 2 ? (int) rai.dimension(2) : 1,
                        (vd == null) ? 0 : vd.dimension(0), (vd == null) ? 0 : vd.dimension(1),
                        (vd == null) ? 0 : vd.dimension(2), (vd == null) ? null : vd.unit());
                snt.setImageData(rai);
                final int channelIdx = vp.state().getSources().indexOf(current); // 0-based, or -1 if not found
                snt.setChannelAndFrame(channelIdx + 1, timepoint + 1); // setChannelAndFrame coerces <=0 to 1
            } catch (final Exception e) {
                SNTUtils.log("BVV: could not sync tracing channel from active source (" + e.getMessage() + ")");
            }
        }

        /**
         * Resolves what {@link #syncChannelFromActiveSource()} would set channel/frame to, without
         * mutating anything (no {@code snt.set...} calls). Used to check whether starting a new path
         * now would change the channel/frame away from one a background batch re-trace is locked to.
         *
         * @return {@code {channel, frame}} (1-based), or null if the active source can't be resolved
         */
        @Override
        protected int[] peekActiveChannelFrame() {
            final VolumeViewerPanel vp = getViewerPanel();
            if (vp == null) return null;
            try {
                final SourceAndConverter<?> current = vp.state().getCurrentSource();
                if (current == null) return null;
                final int timepoint = vp.state().getCurrentTimepoint();
                final int channelIdx = vp.state().getSources().indexOf(current); // 0-based, or -1 if not found
                return new int[]{Math.max(1, channelIdx + 1), Math.max(1, timepoint + 1)};
            } catch (final Exception e) {
                return null;
            }
        }

        private void initializeTracingOverlay(final BigVolumeViewer bvv) {
            if (tracingOverlay != null) tracingOverlay.dispose();
            tracingOverlay = new AnnotationOverlay(adapt(bvv.getViewer()), Bvv.this, renderingOptions);
        }

        @Override
        protected AnnotationOverlay ensureTracingOverlay() {
            if (tracingOverlay == null) initializeTracingOverlay(Bvv.this.getViewer());
            return tracingOverlay;
        }

        @Override
        protected void clearTracingOverlayContents() {
            if (tracingOverlay != null) tracingOverlay.clear();
        }

        @Override
        protected void disposeTracingOverlay() {
            if (tracingOverlay != null) tracingOverlay.dispose();
            tracingOverlay = null;
        }

        @Override
        protected PathOverlay ensurePathOverlay() {
            if (pathOverlay == null) initializePathOverlay(Bvv.this.getViewer());
            return pathOverlay;
        }

        @Override
        protected void clearPathOverlayPreview() {
            if (pathOverlay != null) pathOverlay.updatePaths(); // get rid of the stale preview segment
        }

        /**
         * Updates the tracing status row (see {@link AbstractBigViewer#tracingStatusRow}). Safe to call from any thread:
         * dispatches to the EDT internally
         *
         * @param busy    {@code true} while a search is ongoing (animates the bar, enables Cancel);
         *                {@code false} to reset to idle
         * @param message short status text shown inside the bar (ignored/cleared when {@code !busy})
         */
        @Override
        protected void setTracingStatus(final boolean busy, final String message) {
            if (tracingStatusBar == null) return; // toolbar not built yet
            SwingUtilities.invokeLater(() -> {
                tracingStatusBar.setIndeterminate(busy);
                tracingStatusBar.setString(busy && message != null ? message : "");
                if (tracingCancelButton != null) tracingCancelButton.setEnabled(busy);
            });
        }

        /** Disables the status row/Cancel button while manually tracing (nothing to cancel or report progress on). */
        @Override
        protected void onManualTraceModeChanged(final boolean manualTraceFlag) {
            if (tracingStatusBar != null && tracingCancelButton != null) {
                tracingStatusBar.setEnabled(!manualTraceFlag);
                tracingCancelButton.setEnabled(!manualTraceFlag);
            }
        }

        /**
         * Keeps {@link Bvv#tracingUndoButton} in sync with whether there is anything to undo.
         * Safe to call even before the toolbar is built ({@code tracingUndoButton} null then).
         */
        @Override
        protected void updateUndoButtonState(final boolean hasUndo) {
            if (tracingUndoButton != null) tracingUndoButton.setEnabled(hasUndo);
        }
    }

    /**
     * Java2D overlay that draws coordinate axes and a wire bounding box
     * using the same perspective projection as {@link AnnotationOverlay}.
     * Avoids OpenGL entirely to avoid depth-buffer contamination/ GL state issues.
     */
    private class SceneOverlay implements bdv.viewer.OverlayRenderer {

        volatile boolean showAxes = false;
        volatile boolean showBox = false;
        volatile boolean showSlabPlanes = false;
        volatile boolean showCrosshair = true;

        private int canvasW, canvasH;

        @Override
        public void setCanvasSize(final int w, final int h) {
            canvasW = w;
            canvasH = h;
        }

        @Override
        public void drawOverlays(final java.awt.Graphics g) {
            final long t0 = BvvProfiler.start();
            try {
                drawOverlaysImpl(g);
            } finally {
                BvvProfiler.stop("overlay.scene", t0);
            }
        }

        private void drawOverlaysImpl(final java.awt.Graphics g) {
            if (canvasW == 0 || canvasH == 0) return;
            if (showCrosshair) drawCrosshair((java.awt.Graphics2D) g);
            if (!showAxes && !showBox) return;

            // Get current viewer transform and camera depth
            final VolumeViewerPanel viewer = currentBvv.getViewer();
            final AffineTransform3D t = new AffineTransform3D();
            viewer.state().getViewerTransform(t);
            final double dCam = pathOverlay.overlayRenderer.dCam;
            final double cx = canvasW / 2.0;
            final double cy = canvasH / 2.0;

            final java.awt.Graphics2D g2 = (java.awt.Graphics2D) g.create();
            g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);

            // World → screen projection (same formula as AnnotationOverlay)
            final java.util.function.Function<double[], double[]> project = world -> {
                final double[] v = new double[3];
                t.apply(world, v);
                final double pf = dCam / (dCam + v[2]);
                return new double[]{cx + (v[0] - cx) * pf, cy + (v[1] - cy) * pf, pf};
            };

            // Compute world-space scene bounds from all sources
            final float[] b = sceneBounds();
            if (b == null) {
                g2.dispose();
                return;
            }
            final double x0 = b[0], y0 = b[1], z0 = b[2], x1 = b[3], y1 = b[4], z1 = b[5];

            if (showAxes) {
                g2.setStroke(new java.awt.BasicStroke(4f));
                final float axisLen = 0.20f * (float) Math.min(x1 - x0, Math.min(y1 - y0, z1 - z0));
                drawLine3D(g2, project, new double[]{x0, y0, z0}, new double[]{x0 + axisLen, y0, z0}, new java.awt.Color(220, 60, 60));
                drawLine3D(g2, project, new double[]{x0, y0, z0}, new double[]{x0, y0 + axisLen, z0}, new java.awt.Color(60, 200, 60));
                drawLine3D(g2, project, new double[]{x0, y0, z0}, new double[]{x0, y0, z0 + axisLen}, new java.awt.Color(80, 120, 255));
            }

            g2.setStroke(new java.awt.BasicStroke(1.5f));
            if (showBox) {
                g2.setColor(new java.awt.Color(255, 255, 255, 180));
                // 12 edges of the bounding box
                final double[][] corners = {
                        {x0, y0, z0}, {x1, y0, z0}, {x1, y1, z0}, {x0, y1, z0},
                        {x0, y0, z1}, {x1, y0, z1}, {x1, y1, z1}, {x0, y1, z1}
                };
                final int[][] edges = {
                        {0, 1}, {1, 2}, {2, 3}, {3, 0}, // bottom face
                        {4, 5}, {5, 6}, {6, 7}, {7, 4}, // top face
                        {0, 4}, {1, 5}, {2, 6}, {3, 7}  // verticals
                };
                for (final int[] e : edges)
                    drawLine3D(g2, project, corners[e[0]], corners[e[1]], null);
            }

            if (showBox && showSlabPlanes) {
                // Draw the slab parallelepiped in screen space.
                // Working in viewer-space XY then re-projecting at clip depths magnifies
                // incorrectly because perspective pf differs between the volume depth and
                // the clip plane depths. Correct approach: derive the 2D screen AABB from
                // the already-projected volume box, then build the slab faces within it.
                // This is always zoom-responsive and always bounded by the volume box.
                final double nc = pathOverlay.overlayRenderer.nearClip;
                final double fc = pathOverlay.overlayRenderer.farClip;

                // Screen AABB of the volume bounding box (8 corners already projected)
                double sxMin = Double.MAX_VALUE, sxMax = -Double.MAX_VALUE;
                double syMin = Double.MAX_VALUE, syMax = -Double.MAX_VALUE;
                final double[] wc2 = new double[3];
                for (int i = 0; i < 8; i++) {
                    wc2[0] = (i & 1) == 0 ? x0 : x1;
                    wc2[1] = (i & 2) == 0 ? y0 : y1;
                    wc2[2] = (i & 4) == 0 ? z0 : z1;
                    final double[] s = project.apply(wc2);
                    if (s[2] <= 0) continue;
                    if (s[0] < sxMin) sxMin = s[0];
                    if (s[0] > sxMax) sxMax = s[0];
                    if (s[1] < syMin) syMin = s[1];
                    if (s[1] > syMax) syMax = s[1];
                }
                if (sxMin == Double.MAX_VALUE) { /* all behind camera */ }
                else {
                    // Perspective factor of the volume center at the current zoom/position.
                    // pfVol = 1 is wrong when the volume is not at viewerZ=0 (e.g. zoomed out).
                    final double[] volCentre = {(x0 + x1) / 2.0, (y0 + y1) / 2.0, (z0 + z1) / 2.0};
                    final double[] vcProj = new double[3];
                    t.apply(volCentre, vcProj);
                    final double pfVol  = dCam / (dCam + vcProj[2]);
                    final double pfNear = dCam / (dCam - nc);  // viewerZ = -nc
                    final double pfFar  = dCam / (dCam + fc);  // viewerZ = +fc

                    // Helper: scale screen AABB corners by a perspective ratio around center
                    // (corner = center + (corner-center) * ratio)
                    final double ratioN = pfNear / pfVol;
                    final double ratioF = pfFar  / pfVol;

                    // 8 screen-space corners: 0-3 near face, 4-7 far face
                    final double[][] sc = {
                            {cx + (sxMin-cx)*ratioN, cy + (syMin-cy)*ratioN},  // 0
                            {cx + (sxMax-cx)*ratioN, cy + (syMin-cy)*ratioN},  // 1
                            {cx + (sxMax-cx)*ratioN, cy + (syMax-cy)*ratioN},  // 2
                            {cx + (sxMin-cx)*ratioN, cy + (syMax-cy)*ratioN},  // 3
                            {cx + (sxMin-cx)*ratioF, cy + (syMin-cy)*ratioF},  // 4
                            {cx + (sxMax-cx)*ratioF, cy + (syMin-cy)*ratioF},  // 5
                            {cx + (sxMax-cx)*ratioF, cy + (syMax-cy)*ratioF},  // 6
                            {cx + (sxMin-cx)*ratioF, cy + (syMax-cy)*ratioF}   // 7
                    };

                    final java.awt.Color slabColor = new java.awt.Color(40, 90, 160);
                    final java.awt.Stroke savedStroke = g2.getStroke();
                    g2.setStroke(new java.awt.BasicStroke(1.5f, java.awt.BasicStroke.CAP_BUTT,
                            java.awt.BasicStroke.JOIN_MITER, 4f, new float[]{6f, 4f}, 0f));
                    g2.setColor(slabColor);
                    final int[][] edges = {
                            {0,1},{1,2},{2,3},{3,0},  // near face
                            {4,5},{5,6},{6,7},{7,4},  // far face
                            {0,4},{1,5},{2,6},{3,7}   // pillars
                    };
                    for (final int[] e : edges) {
                        g2.drawLine((int)Math.round(sc[e[0]][0]), (int)Math.round(sc[e[0]][1]),
                                (int)Math.round(sc[e[1]][0]), (int)Math.round(sc[e[1]][1]));
                    }
                    g2.setStroke(savedStroke);
                }
            }

            g2.dispose();
        }

        private void drawLine3D(final java.awt.Graphics2D g2,
                                final java.util.function.Function<double[], double[]> project,
                                final double[] a, final double[] b,
                                final java.awt.Color color) {
            final double[] sa = project.apply(a);
            final double[] sb = project.apply(b);
            if (sa[2] <= 0 || sb[2] <= 0) return; // behind camera
            if (color != null) g2.setColor(color);
            g2.drawLine((int) Math.round(sa[0]), (int) Math.round(sa[1]),
                    (int) Math.round(sb[0]), (int) Math.round(sb[1]));
        }

        /** Returns [minX,minY,minZ, maxX,maxY,maxZ] in world space, or null if no sources. */
        private float[] sceneBounds() {
            if (multiSources.isEmpty()) return null;
            float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, minZ = Float.MAX_VALUE;
            float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
            final AffineTransform3D xfm = new AffineTransform3D();
            final double[] corner = new double[3], world = new double[3];
            for (final BvvMultiSource ms : multiSources) {
                for (final BvvStackSource<?> src : ms.getSources()) {
                    final bdv.viewer.SourceAndConverter<?> sac = src.getSources().getFirst();
                    final net.imglib2.RandomAccessibleInterval<?> rai = sac.getSpimSource().getSource(0, 0);
                    if (rai == null) continue;
                    sac.getSpimSource().getSourceTransform(0, 0, xfm);
                    for (int i = 0; i < 8; i++) {
                        corner[0] = (i & 1) == 0 ? rai.min(0) : rai.max(0);
                        corner[1] = (i & 2) == 0 ? rai.min(1) : rai.max(1);
                        corner[2] = (i & 4) == 0 ? rai.min(2) : rai.max(2);
                        xfm.apply(corner, world);
                        if (world[0] < minX) minX = (float) world[0];
                        if (world[0] > maxX) maxX = (float) world[0];
                        if (world[1] < minY) minY = (float) world[1];
                        if (world[1] > maxY) maxY = (float) world[1];
                        if (world[2] < minZ) minZ = (float) world[2];
                        if (world[2] > maxZ) maxZ = (float) world[2];
                    }
                }
            }
            return minX == Float.MAX_VALUE ? null : new float[]{minX, minY, minZ, maxX, maxY, maxZ};
        }

        /**
         * Draws a small crosshair at the screen center. The crosshair acts as a
         * persistent focal anchor so that after a double-click re-center the user
         * can immediately see where the new focal point is. It is drawn in two
         * passes (dark shadow + light stroke) for visibility against any background.
         */
        private void drawCrosshair(final java.awt.Graphics2D g) {
            final int cx = canvasW / 2;
            final int cy = canvasH / 2;
            final int arm = 12;   // half-length of each arm in pixels
            final int gap =  4;   // gap around the center point

            final java.awt.Graphics2D g2 = (java.awt.Graphics2D) g.create();
            g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING,
                    java.awt.RenderingHints.VALUE_ANTIALIAS_ON);

            // Shadow pass (dark, slightly thicker) for contrast on bright backgrounds.
            g2.setStroke(new java.awt.BasicStroke(2.5f));
            g2.setColor(new java.awt.Color(0, 0, 0, 120));
            g2.drawLine(cx - arm, cy, cx - gap, cy);
            g2.drawLine(cx + gap, cy, cx + arm, cy);
            g2.drawLine(cx, cy - arm, cx, cy - gap);
            g2.drawLine(cx, cy + gap, cx, cy + arm);

            // Foreground pass (white, thinner).
            g2.setStroke(new java.awt.BasicStroke(1.2f));
            g2.setColor(new java.awt.Color(255, 255, 255, 200));
            g2.drawLine(cx - arm, cy, cx - gap, cy);
            g2.drawLine(cx + gap, cy, cx + arm, cy);
            g2.drawLine(cx, cy - arm, cx, cy - gap);
            g2.drawLine(cx, cy + gap, cx, cy + arm);

            g2.dispose();
        }
    }


    static class PathOverlay {
        private final AbstractBigViewer sntViewer;
        private final BigViewerPanel viewerPanel;
        final OverlayRenderer overlayRenderer;

        PathOverlay(final BigViewerPanel viewerPanel, final AbstractBigViewer sntViewer,
                    final PathRenderingOptions renderingOptions) {
            this.sntViewer = sntViewer;
            this.viewerPanel = viewerPanel;
            this.overlayRenderer = new OverlayRenderer(sntViewer, viewerPanel, renderingOptions);
            viewerPanel.addOverlay(overlayRenderer);
        }

        void disableRendering(final boolean disable) {
            overlayRenderer.hide = disable;
            viewerPanel.requestRepaint();
        }

        boolean isRenderingEnable() {
            return !overlayRenderer.hide;
        }

        void updatePaths() {
            final Collection<Tree> trees = filterIsolated(sntViewer.getRenderedTrees());
            overlayRenderer.updatePaths(trees);
            viewerPanel.requestRepaint();
        }

        void updatePaths(final Tree transientTree) {
            final Collection<Tree> trees = new ArrayList<>(sntViewer.getRenderedTrees());
            if (transientTree != null) trees.add(transientTree);
            overlayRenderer.updatePaths(filterIsolated(trees));
            viewerPanel.requestRepaint();
        }

        /**
         * Restricts {@code trees} to the single tree isolated via {@link SNT#setIsolatedTreeID(int)} (e.g.
         * {@code PathManagerUI}'s "Hide others" toolbar button), if any; a no-op passthrough otherwise. Shared by both
         * {@code updatePaths()} overloads above, and since {@code Bdv} reuses this same {@code PathOverlay} class, it
         * covers both viewers.
         */
        private Collection<Tree> filterIsolated(final Collection<Tree> trees) {
            final SNT snt = sntViewer.getSNT();
            if (snt == null || !snt.isTreeIsolationActive()) return trees;
            final int isolatedID = snt.getIsolatedTreeID();
            final List<Tree> filtered = new ArrayList<>();
            for (final Tree tree : trees) {
                if (tree.getTreeID() == isolatedID) filtered.add(tree);
            }
            return filtered;
        }

        /**
         * Lightweight alternative to {@link #updatePaths()} for pure selection changes: patches
         * color/thickness in place for already-rendered trees. See {@link OverlayRenderer#recolor(Tree)}.
         */
        void recolor() {
            boolean changed = false;
            // Snapshot first: getRenderedTrees() is a live view over renderedTrees, and iterating it
            // directly is vulnerable to a concurrent syncPathManagerList()/addTree() call mutating the
            // underlying map mid-loop (see OverlayRenderer#updatePaths for the same fix)
            final java.util.Collection<Tree> snapshot = new ArrayList<>(sntViewer.getRenderedTrees());
            for (final Tree tree : snapshot) {
                if (overlayRenderer.recolor(tree)) changed = true;
            }
            if (changed) viewerPanel.requestRepaint();
        }

        void dispose() {
            if (viewerPanel != null && overlayRenderer != null) {
                viewerPanel.removeOverlay(overlayRenderer);
            }
        }
    }

    /**
     * Renders spherical annotations at {@link SNTPoint} world coordinates.
     * Rendered with CPU (Java2D) but optimized with caching and batched rendering.
     */
    public static class AnnotationOverlay implements AbstractBigViewer.AnnotationOverlay {

        /**
         * Sentinel owner key for the legacy, ownerless single-layer API ({@link #addAnnotation(SNTPoint, float, Color)},
         * {@link #clear()}, {@link #replaceAll(java.util.List, java.util.List, java.util.List)}). Kept as its own
         * layer - like every other owner - so it coexists with owner-scoped layers (e.g. bookmarks, seeds) rather
         * than sharing storage with them; see the class javadoc note below on why layers exist at all.
         */
        private static final Object DEFAULT_LAYER = new Object();

        private final BigViewerPanel viewerPanel;
        private final AnnRenderer annRenderer;
        private final Bvv viewer;
        /**
         * Annotations, partitioned by owner. Independent features (bookmarks/markers, detector-derived
         * seeds, the legacy ownerless API) each get their own list here, so that one feature's
         * clear()/replaceAll() never wipes another's markers - all layers are still rendered together
         * (see {@link #flatten(Map)}/{@link #updateScene()}). LinkedHashMap for deterministic iteration
         * order, which {@link #flatten(Map)} relies on to keep {@link #layerRanges} stable between calls.
         */
        private final Map<Object, List<Annotation>> layers = new LinkedHashMap<>();
        /**
         * [start, end) range each owner occupies in the most recently flattened list, i.e. in
         * {@code annRenderer.frame}/{@code annRenderer.selectedIndex} index space. Replaced by
         * every {@link #updateScene()} call; used to translate owner-local indices to/from the global
         * indices {@link #hitTest(int, int)}/{@link #setSelectedIndex(int)} operate on.
         */
        private volatile Map<Object, int[]> layerRanges = Map.of(); // replaced, never mutated
        private final PathRenderingOptions renderingOptions;

        AnnotationOverlay(final BigViewerPanel viewerPanel, final Bvv viewer, final PathRenderingOptions renderingOptions) {
            this.viewerPanel = viewerPanel;
            this.viewer = viewer;
            this.renderingOptions = renderingOptions;
            this.annRenderer = new AnnRenderer(viewerPanel, renderingOptions);
            viewerPanel.addOverlay(annRenderer);
        }

        AnnotationOverlay(final BigViewerPanel viewerPanel, final PathRenderingOptions renderingOptions) {
            this(viewerPanel, null, renderingOptions);
        }

        private List<Annotation> layer(final Object owner) {
            return layers.computeIfAbsent(owner, k -> new ArrayList<>());
        }

        /**
         * Replace the current annotations with the provided list.
         */
        public void setAnnotations(final Collection<SNTPoint> points, final float radius, final Color color) {
            layer(DEFAULT_LAYER).clear();
            addAnnotations(points, radius, color);
        }

        /**
         * Add annotations to the current list.
         */
        public void addAnnotations(final Collection<SNTPoint> points, final float radius, final Color color) {
            if (points != null) {
                final List<Annotation> list = layer(DEFAULT_LAYER);
                for (SNTPoint p : points) {
                    final Color pColor = (p instanceof Path.PathNode pn) ? pn.getColor() : null;
                    list.add(new Annotation(p, radius, nonNull((pColor == null) ? color : pColor)));
                }
            }
            updateScene();
        }

        /** Annotations must have a color: null falls back to the rendering fallback color */
        private Color nonNull(final Color c) {
            return (c != null) ? c : SNTPrefs.deselectedPathColor();
        }

        /**
         * Add a single annotation.
         */
        public void addAnnotation(final SNTPoint p, final float radius, final Color color) {
            addAnnotation(DEFAULT_LAYER, p, radius, color);
        }

        @Override
        public void addAnnotation(final Object owner, final SNTPoint p, final float radius, final Color color) {
            if (p != null) layer(owner).add(new Annotation(p, radius, nonNull(color)));
            updateScene();
        }

        /**
         * Remove all annotations, from every layer/owner.
         */
        public void clear() {
            clearAll();
        }

        @Override
        public void clearAll() {
            layers.clear();
            updateScene();
        }

        @Override
        public void clear(final Object owner) {
            final List<Annotation> list = layers.get(owner);
            if (list != null) list.clear();
            updateScene();
        }

        public boolean isVisible() {
            return !annRenderer.hide;
        }

        /** Returns the number of annotations currently in the overlay, across all layers/owners. */
        public int getCount() {
            int n = 0;
            for (final List<Annotation> list : layers.values()) n += list.size();
            return n;
        }

        /**
         * Show/hide annotations
         */
        public void setVisible(final boolean visible) {
            annRenderer.hide = !visible;
            viewerPanel.requestRepaint();
        }

        /**
         * Flattens every owner's layer into a single list, in stable (LinkedHashMap) owner order,
         * and records each owner's [start, end) range in {@code ranges} - the mapping the
         * owner-scoped {@link #hitTest(Object, int, int)}/{@link #setSelectedIndex(Object, int)}
         * need to translate between an owner-local index and the global index space
         * {@code annRenderer} actually renders/hit-tests against.
         */
        private List<Annotation> flatten(final Map<Object, int[]> ranges) {
            final List<Annotation> flat = new ArrayList<>(getCount());
            for (final Map.Entry<Object, List<Annotation>> e : layers.entrySet()) {
                final int start = flat.size();
                flat.addAll(e.getValue());
                ranges.put(e.getKey(), new int[]{start, flat.size()});
            }
            return flat;
        }

        /**
         * Ensure renderers/nodes reflect current annotation list.
         */
        public void updateScene() {
            final Map<Object, int[]> ranges = new LinkedHashMap<>();
            final List<Annotation> flat = flatten(ranges);
            layerRanges = ranges;
            // The renderer keeps its own copy of the ranges, tied to the screen data computed from this very list
            annRenderer.setAnnotations(flat, ranges);
            viewerPanel.requestRepaint();
        }

        @Override
        public void setSelectedIndex(final int index) {
            if (annRenderer.selectedIndex == index) return;
            annRenderer.selectedIndex = index;
            viewerPanel.requestRepaint();
        }

        @Override
        public void setSelectedIndex(final Object owner, final int index) {
            final int[] range = layerRanges.get(owner);
            if (range == null || index < 0 || range[0] + index >= range[1]) {
                setSelectedIndex(-1);
            } else {
                setSelectedIndex(range[0] + index);
            }
        }

        /**
         * Hit-tests the last-rendered screen circles against (screenX, screenY).
         * Uses a minimum hit radius of 4 px so tiny markers remain clickable.
         */
        @Override
        public int hitTest(final int screenX, final int screenY) {
            final AnnRenderer.Frame frame = annRenderer.frame;
            if (frame == null) return -1;
            final AnnRenderer.AnnotationScreenData[] data = frame.data();
            for (int i = 0; i < data.length; i++) {
                if (data[i] == null || !data[i].visible) continue;
                final double dx = screenX - data[i].screenX;
                final double dy = screenY - data[i].screenY;
                final double r  = Math.max(data[i].screenRadius, 4.0);
                if (dx * dx + dy * dy <= r * r) return i;
            }
            return -1;
        }

        /**
         * Owner-scoped hit-test: same screen-circle test as {@link #hitTest(int, int)}, restricted to
         * {@code owner}'s own [start, end) range within the flattened, currently-rendered annotation
         * list (see {@link #layerRanges}), with the result translated back to an owner-local index.
         */
        @Override
        public int hitTest(final Object owner, final int screenX, final int screenY) {
            // Screen data and layer ranges must come from the same flattened list: both are read from one frame,
            // so a concurrent updateScene() cannot make an index from one list address another
            final AnnRenderer.Frame frame = annRenderer.frame;
            if (frame == null) return -1;
            final AnnRenderer.AnnotationScreenData[] data = frame.data();
            final int[] range = frame.source().ranges().get(owner);
            if (range == null) return -1;
            final int end = Math.min(range[1], data.length);
            for (int i = range[0]; i < end; i++) {
                if (data[i] == null || !data[i].visible) continue;
                final double dx = screenX - data[i].screenX;
                final double dy = screenY - data[i].screenY;
                final double r  = Math.max(data[i].screenRadius, 4.0);
                if (dx * dx + dy * dy <= r * r) return i - range[0];
            }
            return -1;
        }

        /**
         * Replaces all annotations in one shot with a single repaint.
         * Overrides the default to avoid the per-call repaints from
         * clear() and addAnnotation(), which can produce visible flicker.
         */
        @Override
        public void replaceAll(final java.util.List<sc.fiji.snt.util.SNTPoint> points,
                               final java.util.List<Float>                     sizes,
                               final java.util.List<java.awt.Color>            colors) {
            replaceAll(DEFAULT_LAYER, points, sizes, colors);
        }

        /**
         * Owner-scoped variant: replaces only {@code owner}'s layer with a single repaint, leaving
         * every other owner's annotations (bookmarks, seeds, the legacy ownerless layer, ...)
         * untouched. This is what {@code BookmarkManager} and {@code SeedOverlayBigViewerHandler}
         * use, each with its own owner key, so neither wipes the other's markers.
         */
        @Override
        public void replaceAll(final Object owner,
                               final java.util.List<sc.fiji.snt.util.SNTPoint> points,
                               final java.util.List<Float>                     sizes,
                               final java.util.List<java.awt.Color>            colors) {
            final List<Annotation> list = layer(owner);
            list.clear();
            for (int i = 0; i < points.size(); i++) {
                final java.awt.Color c = (colors.get(i) != null) ? colors.get(i) : java.awt.Color.YELLOW;
                final sc.fiji.snt.util.SNTPoint p = points.get(i);
                if (p != null) list.add(new Annotation(p, sizes.get(i), c));
            }
            updateScene(); // single repaint
        }

        /** Syncs camera/slab params from OverlayRenderer so perspective and clipping are consistent. */
        void setCamParams(final double dCam, final double nearClip, final double farClip) {
            annRenderer.dCamAnn     = dCam;
            annRenderer.nearClipAnn = nearClip;
            annRenderer.farClipAnn  = farClip;
            // Base params reflect the full-volume clip planes (never narrowed by slab).
            // Update them only when slab view is not active, so that the unconditional
            // scene-boundary cull (viewerZ outside [-baseNear, baseFar]) always fires,
            // independently of the "Slab Annotations" toggle.
            if (!renderingOptions.isSlabActive()) {
                annRenderer.baseNearClipAnn = nearClip;
                annRenderer.baseFarClipAnn  = farClip;
            }
        }

        void dispose() {
            if (viewerPanel != null && annRenderer != null) {
                viewerPanel.removeOverlay(annRenderer);
            }
        }

        /**
         * Optimized annotation renderer with caching and batched drawing.
         * Uses BigViewerPanel so it works with both BDV and BVV.
         * For BDV, dCamAnn = Double.MAX_VALUE yields pf = 1.0 (orthographic).
         */
        class AnnRenderer implements bdv.viewer.OverlayRenderer {

            // Camera parameters kept in sync w/ OverlayRenderer via AnnotationOverlay.setCamParams()
            double dCamAnn     = BvvUtils.DEFAULT_D_CAM;
            double nearClipAnn = BvvUtils.DEFAULT_NEAR_CLIP;
            double farClipAnn  = BvvUtils.DEFAULT_FAR_CLIP;
            // Full-volume scene boundary. Never narrowed by slab activation.
            // Used for the unconditional depth cull that always hides annotations
            // outside the rendered volume, regardless of the Slab Annotations toggle.
            double baseNearClipAnn = BvvUtils.DEFAULT_NEAR_CLIP;
            double baseFarClipAnn  = BvvUtils.DEFAULT_FAR_CLIP;
            private final BigViewerPanel viewerPanel;
            private final PathRenderingOptions renderingOptions;
            private final AffineTransform3D viewerTransform = new AffineTransform3D();
            // === CACHING ===
            private final AffineTransform3D cachedTransform = new AffineTransform3D();
            // Reusable coordinate arrays
            private final double[] worldCoords = new double[3];
            private final double[] viewerCoords = new double[3];
            boolean hide;
            int selectedIndex = -1;
            /** Flattened annotations together with the owner ranges they were flattened with */
            private record Source(List<Annotation> list, Map<Object, int[]> ranges) {}

            /** Screen data and the {@link AnnotationOverlay.AnnRenderer.Source} it was computed from */
            private record Frame(AnnotationScreenData[] data, AnnotationOverlay.AnnRenderer.Source source) {}

            // Source annotations: a single volatile reference, so that readers (painter thread, hit tests on the
            // EDT) always see a consistent list/ranges pair, and a list that does not change size mid-iteration
            private volatile Source source = new Source(List.of(), Map.of());
            private volatile boolean cacheValid = false;
            // Cached screen data. Volatile: computeScreenData() only ever publishes a fully-built
            // local array here in a single reference store (see below), so a concurrent
            // invalidateCache() - e.g. triggered from a background-thread SeedOverlay update -
            // can only ever observe the previous complete array or null, never a partially-filled one
            private volatile Frame frame;
            // Canvas dimensions cache
            private int canvasWidth, canvasHeight;
            private double centerX, centerY;

            AnnRenderer(final BigViewerPanel viewerPanel, final PathRenderingOptions renderingOptions) {
                this.viewerPanel = viewerPanel;
                this.renderingOptions = renderingOptions;
            }

            void setAnnotations(final List<Annotation> list, final Map<Object, int[]> ranges) {
                this.source = new Source((list != null) ? new ArrayList<>(list) : new ArrayList<>(),
                        (ranges != null) ? ranges : Map.of());
                invalidateCache();
            }

            void invalidateCache() {
                cacheValid = false;
                frame = null;
            }

            @Override
            public void drawOverlays(final Graphics g) {
                final long t0 = BvvProfiler.start();
                try {
                    drawOverlaysImpl(g);
                } finally {
                    BvvProfiler.stop("overlay.annotations", t0);
                }
            }

            private void drawOverlaysImpl(final Graphics g) {
                if (source.list().isEmpty() || hide) return;

                // Update canvas dimensions
                canvasWidth = viewerPanel.getDisplayWidth();
                canvasHeight = viewerPanel.getDisplayHeight();
                centerX = canvasWidth / 2.0;
                centerY = canvasHeight / 2.0;

                // Check if transform changed
                synchronized (viewerTransform) {
                    viewerPanel.getViewerTransform(viewerTransform);
                }

                if (!transformEquals(viewerTransform, cachedTransform)) {
                    cachedTransform.set(viewerTransform);
                    cacheValid = false;
                }

                // Compute screen data if needed
                // A frame computed from a list that has since been replaced (updateScene() racing with a
                // computation in progress) is stale, whatever cacheValid says
                final Frame cached = frame;
                if (!cacheValid || cached == null || cached.source() != source) {
                    computeScreenData();
                    cacheValid = true;
                }

                // Snapshot the volatile field once for this frame: guaranteed complete or null,
                // never partially built, even if another thread invalidates mid-frame
                final Frame currentFrame = frame;
                if (currentFrame == null) return;
                final AnnotationScreenData[] frameData = currentFrame.data();

                // Get clipping info
                final boolean doClip = renderingOptions.isClippingEnabled();
                final double[] clipPos = doClip ? getClipPosition() : null;
                final float clipDist = renderingOptions.clippingDistance;

                final Graphics2D g2d = setupGraphics(g);

                // Batch by color for more efficient rendering
                final Map<Color, List<Integer>> colorBatches = new HashMap<>();

                for (int i = 0; i < frameData.length; i++) {
                    final AnnotationScreenData data = frameData[i];

                    // Skip off-screen
                    if (!data.visible) continue;

                    // Cursor Z-clipping (3D Euclidean distance)
                    if (doClip) {
                        final double dx = data.worldX - clipPos[0];
                        final double dy = data.worldY - clipPos[1];
                        final double dz = data.worldZ - clipPos[2];
                        if (dx*dx + dy*dy + dz*dz > clipDist * clipDist) continue;
                    }

                    // Scene boundary clip (always active): hide annotations outside the
                    // full-volume near/far planes. baseNearClipAnn/baseFarClipAnn are
                    // never narrowed by slab activation, so this fires even when the
                    // Slab Annotations toggle is off or the slab controls are not shown.
                    if (data.viewerZ > baseFarClipAnn || data.viewerZ < -baseNearClipAnn) continue;

                    // Slab clip (toggle-controlled): when a slab view is active and the
                    // Slab Annotations toggle is on, additionally restrict to the narrower
                    // slab clip planes (nearClipAnn/farClipAnn = slab bounds).
                    if (renderingOptions.isClipAnnotationsToSlab()) {
                        if (data.viewerZ > farClipAnn || data.viewerZ < -nearClipAnn) continue;
                    }

                    // Skip subpixel annotations
                    if (data.screenRadius < 0.5) continue;

                    final Color drawColor = (i == selectedIndex)
                            ? sc.fiji.snt.util.SNTColor.contrastHueColor(data.color)
                            : data.color;
                    colorBatches.computeIfAbsent(drawColor, k -> new ArrayList<>()).add(i);
                }

                // Draw batches
                for (final Map.Entry<Color, List<Integer>> entry : colorBatches.entrySet()) {
                    g2d.setColor(entry.getKey());
                    for (final int idx : entry.getValue()) {
                        final AnnotationScreenData data = frameData[idx];
                        final int d = (int) Math.round(2 * data.screenRadius);
                        final int x = (int) Math.round(data.screenX - data.screenRadius);
                        final int y = (int) Math.round(data.screenY - data.screenRadius);
                        g2d.fillOval(x, y, d, d);
                    }
                }

                g2d.dispose();
            }

            private void computeScreenData() {
                final Source snapshot = source; // one list for the whole computation
                final List<Annotation> annotations = snapshot.list();
                final AnnotationScreenData[] local = new AnnotationScreenData[annotations.size()];

                final double margin = 100.0;

                // Extract the current pixels-per-world-unit scale from the viewer transform.
                // Column magnitude of the affine = scale factor; average X and Y columns.
                final double scaleX = Math.sqrt(
                        viewerTransform.get(0, 0) * viewerTransform.get(0, 0) +
                                viewerTransform.get(1, 0) * viewerTransform.get(1, 0) +
                                viewerTransform.get(2, 0) * viewerTransform.get(2, 0));
                final double scaleY = Math.sqrt(
                        viewerTransform.get(0, 1) * viewerTransform.get(0, 1) +
                                viewerTransform.get(1, 1) * viewerTransform.get(1, 1) +
                                viewerTransform.get(2, 1) * viewerTransform.get(2, 1));
                final double scale = (scaleX + scaleY) / 2.0;

                for (int i = 0; i < annotations.size(); i++) {
                    final Annotation ann = annotations.get(i);
                    final AnnotationScreenData data = new AnnotationScreenData();

                    // World coordinates
                    worldCoords[0] = ann.p.getX();
                    worldCoords[1] = ann.p.getY();
                    worldCoords[2] = ann.p.getZ();
                    data.worldX = worldCoords[0];
                    data.worldY = worldCoords[1];
                    data.worldZ = worldCoords[2];

                    // Transform to viewer coordinates
                    viewerTransform.apply(worldCoords, viewerCoords);
                    data.viewerZ = viewerCoords[2]; // screen-space Z for slab clipping

                    // Perspective projection.
                    // ann.radiusUm is in physical (world-space) units. Multiplying by
                    // scale converts it to screen pixels at the current zoom level, then
                    // pf applies perspective foreshortening, matching path node rendering.
                    final double pf = dCamAnn / (dCamAnn + viewerCoords[2]);
                    data.screenX = centerX + (viewerCoords[0] - centerX) * pf;
                    data.screenY = centerY + (viewerCoords[1] - centerY) * pf;
                    data.screenRadius = Math.max(1.0, ann.radiusUm * scale * pf);
                    data.color = ann.color;

                    // Visibility check
                    data.visible = data.screenX >= -margin && data.screenY >= -margin &&
                            data.screenX <= canvasWidth + margin &&
                            data.screenY <= canvasHeight + margin;

                    local[i] = data;
                }

                // Publish the fully-built array in one atomic reference store; a concurrent
                // invalidateCache() can now only ever null the field or leave the previous
                // complete array in place, never observe a partially-filled one
                frame = new Frame(local, snapshot);
            }

            private double[] getClipPosition() {
                final double[] pos = new double[3];
                // we need to guard against NPE: viewer is null when this AnnotationOverlay was built
                // AnnotationOverlay(BigViewerPanel, PathRenderingOptions): findClickRayMaxima() is
                // Bvv-only, so we eed to guard against it
                final double[] peak = (viewer != null) ? viewer.findClickRayMaxima() : null;
                if (peak != null) { pos[0] = peak[0]; pos[1] = peak[1]; pos[2] = peak[2]; }
                else viewerPanel.getGlobalMouseCoordinates(RealPoint.wrap(pos)); // fallback to focal-plane intersection
                return pos;
            }

            private boolean transformEquals(final AffineTransform3D a, final AffineTransform3D b) {
                for (int i = 0; i < 3; i++) {
                    for (int j = 0; j < 4; j++) {
                        if (Math.abs(a.get(i, j) - b.get(i, j)) > 1e-9) return false;
                    }
                }
                return true;
            }

            private Graphics2D setupGraphics(final Graphics g) {
                final Graphics2D g2d = (Graphics2D) g.create();
                g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                if (renderingOptions.getTransparency() < 1.0f) {
                    g2d.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER,
                            renderingOptions.getTransparency()));
                }
                return g2d;
            }

            @Override
            public void setCanvasSize(final int width, final int height) {
                if (width != canvasWidth || height != canvasHeight) {
                    invalidateCache();
                }
            }

            /**
             * Cached screen-space data for a single annotation
             */
            private static class AnnotationScreenData {
                double screenX, screenY;
                double screenRadius;
                double worldX, worldY, worldZ;
                double viewerZ; // screen-space Z for slab clipping
                Color color;
                boolean visible;
            }
        }

        private record Annotation(SNTPoint p, float radiusUm, Color color) {
        }
    }

    /**
     * Optimized overlay renderer for drawing SNT paths.
     * Uses caching, batching, bounding box culling, and LOD to improve performance.
     * Uses BigViewerPanel so it works with both BDV and BVV.
     * For BDV, set dCam = Double.MAX_VALUE; the formula dCam/(dCam+z) then yields 1.0 (orthographic).
     */
    static class OverlayRenderer implements bdv.viewer.OverlayRenderer {
        final AbstractBigViewer viewer;
        final BigViewerPanel viewerPanel;
        final PathRenderingOptions renderingOptions;
        final AffineTransform3D viewerTransform = new AffineTransform3D();
        private final AffineTransform3D cachedTransform = new AffineTransform3D();
        // Cached screen data per tree, keyed by tree label rather than Tree object identity:
        // PathAndFillManager#getTrees() builds brand-new Tree instances on every call
        private final Map<String, TreeScreenData> screenDataCache = new HashMap<>();
        // Reusable coordinate arrays (avoid allocation in render loop)
        private final double[] worldCoords = new double[3];
        private final double[] viewerCoords = new double[3];
        private final double[] screenBoundsMin = new double[2];
        private final double[] screenBoundsMax = new double[2];
        private final double[] clipPosReuse = new double[3];
        // Reusable Path2D for batched drawing
        private final Path2D.Double batchPath = new Path2D.Double();
        boolean hide;
        // Camera parameters
        double dCam;
        double nearClip;
        double farClip;
        // === CACHING ===
        private Collection<Tree> trees = new ArrayList<>();
        private boolean cacheValid = false;
        // Canvas dimensions cache
        private int canvasWidth, canvasHeight;
        private double centerX, centerY;
        // Which paths a tree contributes to its cached screen data depends on the current timepoint and on
        // snt.showOnlyActiveCTposPaths Neither  is reflected in a tree's structuralFingerprint, so track
        // them separately here and invalidate the cache  whenever either one changes between frames
        private int lastTimepoint = -1;
        private boolean lastShowOnlyActiveCTposPaths = false;
        // True while the view transform changes between frames. Anti-aliasing and node caps are skipped then
        // (cheap frames while navigating); a repaint is scheduled once the view settles. Opt out of this with
        // -Dsnt.bvv.moveAA=true
        private static final boolean KEEP_AA_WHILE_MOVING = Boolean.getBoolean("snt.bvv.moveAA");
        private boolean moving;
        private javax.swing.Timer settleTimer;

        OverlayRenderer(final AbstractBigViewer viewer, final BigViewerPanel viewerPanel, final PathRenderingOptions renderingOptions) {
            this.viewer = viewer;
            this.viewerPanel = viewerPanel;
            this.renderingOptions = renderingOptions;
            // BVV: dCam is overridden after image loading via computeCamParams().
            // BDV: caller sets dCam = Double.MAX_VALUE so pf = dCam/(dCam+z) = 1.0 (orthographic).
            dCam = BvvUtils.DEFAULT_D_CAM;
            nearClip = BvvUtils.DEFAULT_NEAR_CLIP;
            farClip = BvvUtils.DEFAULT_FAR_CLIP;
        }

        void updatePaths(final Collection<Tree> trees) {
            this.trees = new ArrayList<>(trees.stream().filter(Objects::nonNull).toList());
            // Only drop cache entries for trees that are new or structurally changed (path/node
            // count differs from last time); an untouched tree keeps its cached screen data across
            // this sync, instead of every tree in the scene being recomputed on every single edit
            final Set<String> currentLabels = new HashSet<>();
            for (final Tree tree : this.trees) { // iterate the snapshot just taken above
                final String label = tree.getLabel();
                currentLabels.add(label);
                final long fp = structuralFingerprint(tree);
                final TreeScreenData cached = screenDataCache.get(label);
                if (cached == null || cached.structuralFingerprint != fp) {
                    screenDataCache.remove(label); // stale or missing: recomputed lazily on next draw
                }
            }
            // Trees deleted entirely (all their paths removed) must not linger in the cache
            screenDataCache.keySet().retainAll(currentLabels);
        }

        /**
         * Cheap structural signature (path count, per-path node count, and path identity) used to
         * detect whether a tree's data has actually changed since it was last cached. Deliberately
         * excludes color/selection state, which pure selection changes patch in place via
         * {@link #recolor(Tree)} without ever needing a full geometry recompute.
         */
        private static long structuralFingerprint(final Tree tree) {
            long fp = 1125899906842597L;
            for (final Path path : tree.list()) {
                fp = fp * 31 + path.size();
                fp = fp * 31 + System.identityHashCode(path);
            }
            return fp;
        }

        void invalidateCache() {
            cacheValid = false;
            screenDataCache.clear();
        }

        /** Extra screen-space radius (px) added around a selected path for the outline halo. */
        private static final double SELECTION_HALO_MARGIN_PX = 2.5;

        /**
         * (Re)builds {@code data.haloSegments}: an enlarged, flat-colored copy of every segment
         * (and branch connector) belonging to a currently-selected path. Drawn before the path's
         * own batch so the normal color/radius shows through the middle, leaving a visible rim.
         * Unlike {@code selectedBoost}, the margin is additive and not clamped by
         * {@link PathRenderingOptions#getMaxThickness()}, so selection stays visible even for
         * custom-colored paths (no color swap) or paths already at the thickness cap.
         */
        private void rebuildHaloSegments(final TreeScreenData data) {
            data.haloSegments.clear();
            final Color haloColor = SNTPrefs.selectedPathColor();
            for (final Map.Entry<Path, PathScreenData> entry : data.byPath.entrySet()) {
                if (!entry.getKey().isSelected()) continue;
                final PathScreenData pathData = entry.getValue();
                for (final SegmentData seg : pathData.segments) {
                    if (seg == null) continue;
                    data.haloSegments.add(haloCopy(seg, haloColor));
                }
                if (pathData.branchConnector != null) {
                    data.haloSegments.add(haloCopy(pathData.branchConnector, haloColor));
                }
            }
        }

        private SegmentData haloCopy(final SegmentData seg, final Color haloColor) {
            final SegmentData halo = new SegmentData();
            halo.x1 = seg.x1; halo.y1 = seg.y1; halo.x2 = seg.x2; halo.y2 = seg.y2;
            halo.r1 = seg.r1 + SELECTION_HALO_MARGIN_PX;
            halo.r2 = seg.r2 + SELECTION_HALO_MARGIN_PX;
            halo.worldZ1 = seg.worldZ1; halo.worldZ2 = seg.worldZ2;
            halo.viewerZ1 = seg.viewerZ1; halo.viewerZ2 = seg.viewerZ2;
            halo.color1 = haloColor; halo.color2 = haloColor;
            return halo;
        }

        /**
         * Patches color and thickness in place for every path in {@code tree}'s cached screen data,
         * reusing already-projected positions (screenX/Y, worldZ, viewerZ) instead of re-running the
         * viewer-transform projection. Used for pure selection changes (see {@code Bvv#updateSelection}),
         * by far the most frequent trigger, which otherwise don't need any geometry recomputed at all.
         *
         * @return true if a cached entry was found and patched; false if this tree isn't cached yet
         *         (nothing to do: the next full sync computes it from scratch anyway)
         */
        boolean recolor(final Tree tree) {
            final TreeScreenData data = screenDataCache.get(tree.getLabel());
            if (data == null) return false;
            final double avgScale = getAverageScale();
            final double maxR = renderingOptions.getMaxThickness() / 2.0;
            final double minR = renderingOptions.getMinThickness() / 2.0;
            for (final Path path : tree.list()) {
                final PathScreenData pathData = data.byPath.get(path);
                if (pathData == null) continue; // added/removed since cached; next full sync will pick it up
                final boolean customColor = renderingOptions.displayCustomPathColors && path.hasCustomColor();
                final boolean selected = path.isSelected();
                Color color = SNTPrefs.deselectedPathColor();
                if (selected && !customColor) color = SNTPrefs.selectedPathColor();
                else if (customColor) color = path.getColor(); // never null when hasCustomColor() true
                final boolean hasNodeColors = path.hasNodeColors();
                final double selectedBoost = selected ? 1.5 : 1.0;
                for (int i = 0; i < pathData.size; i++) {
                    // Reuse the already-cached depth (viewerZ) to rederive the perspective factor,
                    // instead of re-applying the viewer transform to the node's world coordinates
                    final double pf = dCam / (dCam + pathData.viewerZ[i]);
                    final Path.PathNode node = path.getNode(i);
                    final double r = renderingOptions.isUsePathRadius() && node.getRadius() > 0
                            ? node.getRadius() : minR;
                    pathData.screenRadius[i] = Math.max(0.5,
                            Math.min(r * renderingOptions.getThicknessMultiplier() * selectedBoost, maxR) * avgScale * pf);
                    final Color nodeColor = hasNodeColors ? node.getColor() : null;
                    pathData.colors[i] = dimmedOrSame(path, (nodeColor != null) ? nodeColor : color);
                }
                for (int i = 0; i < pathData.size - 1; i++) {
                    final SegmentData seg = pathData.segments[i];
                    if (seg == null) continue;
                    seg.r1 = pathData.screenRadius[i];
                    seg.r2 = pathData.screenRadius[i + 1];
                    seg.color1 = pathData.colors[i];
                    seg.color2 = pathData.colors[i + 1];
                }
                if (pathData.branchConnector != null) {
                    // r1/color1 mirror r2/color2: computeScreenData() reuses the child's own first-node
                    // radius/color for both ends (the parent's exact radius at the branch node isn't
                    // readily available in this per-child loop)
                    pathData.branchConnector.r1 = pathData.screenRadius[0];
                    pathData.branchConnector.r2 = pathData.screenRadius[0];
                    pathData.branchConnector.color1 = pathData.colors[0];
                    pathData.branchConnector.color2 = pathData.colors[0];
                }
            }
            data.buildBatches(); // colors changed: segments need regrouping by color
            rebuildHaloSegments(data);
            return true;
        }

        @Override
        public void drawOverlays(final Graphics g) {
            final long t0 = BvvProfiler.start();
            try {
                drawOverlaysImpl(g);
            } finally {
                BvvProfiler.stop("overlay.paths", t0);
            }
        }

        private void drawOverlaysImpl(final Graphics g) {
            if (trees.isEmpty() || hide) return;

            // Update canvas dimensions
            canvasWidth = viewerPanel.getDisplayWidth();
            canvasHeight = viewerPanel.getDisplayHeight();
            centerX = canvasWidth / 2.0;
            centerY = canvasHeight / 2.0;

            // Check if transform changed
            synchronized (viewerTransform) {
                viewerPanel.getViewerTransform(viewerTransform);
            }

            moving = false;
            if (!transformEquals(viewerTransform, cachedTransform)) {
                cachedTransform.set(viewerTransform);
                cacheValid = false;
                if (!KEEP_AA_WHILE_MOVING) {
                    moving = true;
                    scheduleSettleRepaint();
                }
            }

            // Check if the active-CT-only filter or the current timepoint changed: either can change
            // which paths a tree's cached screen data should include
            final boolean showOnlyActiveCTposPaths = viewer.snt != null && viewer.snt.isShowOnlyActiveCTposPaths();
            final int currentTimepoint = viewerPanel.getCurrentTimepoint();
            if (showOnlyActiveCTposPaths != lastShowOnlyActiveCTposPaths
                    || (showOnlyActiveCTposPaths && currentTimepoint != lastTimepoint)) {
                cacheValid = false;
            }
            lastShowOnlyActiveCTposPaths = showOnlyActiveCTposPaths;
            lastTimepoint = currentTimepoint;

            final Graphics2D g2d = setupGraphics(g);

            // Get current clipping state
            final double[] clipPos = renderingOptions.isClippingEnabled() ? getClipPosition() : null;

            for (final Tree tree : trees) {
                if (cacheValid) {
                    // Cache-hit frame: use stored visibility w/o bbox reprojection
                    final TreeScreenData cached = screenDataCache.get(tree.getLabel());
                    if (cached != null && !cached.visible) continue;
                } else {
                    // Cache-miss frame: recompute visibility and store it
                    if (!isTreePotentiallyVisible(tree)) {
                        // Store invisible result so next cache-hit skips it too
                        final TreeScreenData existing = screenDataCache.get(tree.getLabel());
                        if (existing != null) existing.visible = false;
                        continue;
                    }
                }
                drawTreeOptimized(g2d, tree, clipPos);
            }

            // Mark cache valid after all trees have been (re)computed this frame.
            cacheValid = true;

            g2d.dispose();
        }

        /**
         * Quick rejection test using tree's bounding box.
         * Projects all 8 corners to screen space and checks overlap with canvas.
         */
        private boolean isTreePotentiallyVisible(final Tree tree) {
            final BoundingBox bbox = tree.getBoundingBox();
            if (bbox == null) return true; // this should never happen

            final PointInImage origin = bbox.origin();
            final PointInImage opposite = bbox.originOpposite();

            if (origin == null || opposite == null) return true;

            // Fast Z-range cull against slab: No projection needed, just world-space comparison.
            // This can skip entire trees before the more expensive screen projection
            if (renderingOptions.isClipPathsToSlab()) {
                final double treeZMin = Math.min(origin.getZ(), opposite.getZ());
                final double treeZMax = Math.max(origin.getZ(), opposite.getZ());
                if (treeZMax < renderingOptions.getSlabZMin() ||
                        treeZMin > renderingOptions.getSlabZMax()) return false;
            }

            final double[] worldMin = {origin.getX(), origin.getY(), origin.getZ()};
            final double[] worldMax = {opposite.getX(), opposite.getY(), opposite.getZ()};

            projectBoundsToScreen(worldMin, worldMax, screenBoundsMin, screenBoundsMax);

            // Check if projected bounds overlap with canvas (with margin for thick paths)
            final double margin = renderingOptions.getMaxThickness();
            return screenBoundsMax[0] >= -margin && screenBoundsMin[0] <= canvasWidth + margin &&
                    screenBoundsMax[1] >= -margin && screenBoundsMin[1] <= canvasHeight + margin;
        }

        /**
         * Projects a 3D bounding box to screen space, computing the 2D AABB.
         */
        private void projectBoundsToScreen(final double[] worldMin, final double[] worldMax,
                                           final double[] screenMin, final double[] screenMax) {
            screenMin[0] = Double.MAX_VALUE;
            screenMin[1] = Double.MAX_VALUE;
            screenMax[0] = -Double.MAX_VALUE;
            screenMax[1] = -Double.MAX_VALUE;

            // Project all 8 corners of the bounding box
            for (int i = 0; i < 8; i++) {
                worldCoords[0] = ((i & 1) == 0) ? worldMin[0] : worldMax[0];
                worldCoords[1] = ((i & 2) == 0) ? worldMin[1] : worldMax[1];
                worldCoords[2] = ((i & 4) == 0) ? worldMin[2] : worldMax[2];

                viewerTransform.apply(worldCoords, viewerCoords);

                final double pf = dCam / (dCam + viewerCoords[2]);
                final double sx = centerX + (viewerCoords[0] - centerX) * pf;
                final double sy = centerY + (viewerCoords[1] - centerY) * pf;

                screenMin[0] = Math.min(screenMin[0], sx);
                screenMin[1] = Math.min(screenMin[1], sy);
                screenMax[0] = Math.max(screenMax[0], sx);
                screenMax[1] = Math.max(screenMax[1], sy);
            }
        }

        private double[] getClipPosition() {
            if (viewer instanceof Bvv bvv) {
                final double[] peak = bvv.findClickRayMaxima();
                if (peak != null) {
                    clipPosReuse[0] = peak[0];
                    clipPosReuse[1] = peak[1];
                    clipPosReuse[2] = peak[2];
                } else
                    viewerPanel.getGlobalMouseCoordinates(RealPoint.wrap(clipPosReuse)); // fallback to focal-plane intersection
            } else {
                viewerPanel.getGlobalMouseCoordinates(RealPoint.wrap(clipPosReuse)); // fallback to focal-plane intersection
            }
            return clipPosReuse;
        }

        private void drawTreeOptimized(final Graphics2D g2d, final Tree tree, final double[] clipPos) {
            // Get or compute screen data (cache miss = transform changed, new tree, or structural edit)
            TreeScreenData screenData = screenDataCache.get(tree.getLabel());
            if (screenData == null || !cacheValid) {
                screenData = computeScreenData(tree);
                screenData.visible = true; // visible confirmed by isTreePotentiallyVisible above
                screenDataCache.put(tree.getLabel(), screenData);
            }

            // Use pre-built batches w/o HashMap/ArrayList/SegmentData allocation per frame.
            // Clipping is applied at draw time: skip segments w/ both endpoints outside the slab
            final boolean doClip = clipPos != null;
            final float clipDist = renderingOptions.clippingDistance;

            // Outline halo for selected path(s), drawn first so the normal-colored fill sits on
            // top of it, leaving a visible rim (see #rebuildHaloSegments)
            if (!screenData.haloSegments.isEmpty()) {
                drawBatch(g2d, SNTPrefs.selectedPathColor(), screenData.haloSegments, doClip, clipPos, clipDist);
            }

            for (final Map.Entry<Color, List<SegmentData>> entry : screenData.batches.entrySet()) {
                drawBatch(g2d, entry.getKey(), entry.getValue(), doClip, clipPos, clipDist);
            }
        }

        private TreeScreenData computeScreenData(final Tree tree) {
            final TreeScreenData data = new TreeScreenData();
            data.structuralFingerprint = structuralFingerprint(tree);

            // Extract scale from transform once
            final double avgScale = getAverageScale();

            // Mirrors TracerCanvas's per-path CT check for the classic 2D canvas. Channel is deliberately
            // not checked here: BDV/BVV composite channel sources simultaneously rather than exposing a
            // single exclusively-displayed channel, so there is no live equivalent of imp.getC() to compare
            // against; only the timepoint (which BDV/BVV do track live) is filtered
            final boolean filterByCTpos = viewer.snt != null && viewer.snt.isShowOnlyActiveCTposPaths();
            final int currentFrame = viewerPanel.getCurrentTimepoint() + 1; // Path#getFrame() is 1-based

            // Rendering-only "dislodge from signal" nudge (renderingOptions.pathOffset, set via the
            // viewer's own "Annotations Offset..." toggle (AbstractBigViewer#setCanvasOffsetAction)).
            // Deliberately a single value shared by the whole scene, read here rather than per-Path:
            // Applies to neurite/Path geometry only, not to point annotations/markers (AnnRenderer#computeScreenData):
            // a marker denotes a location, it is not meant to be "peeked" alongside the signal the way a Path is
            final SNTPoint pathOffset = renderingOptions.pathOffset;
            final double offX = pathOffset != null ? pathOffset.getX() : 0;
            final double offY = pathOffset != null ? pathOffset.getY() : 0;
            final double offZ = pathOffset != null ? pathOffset.getZ() : 0;

            for (final Path path : tree.list()) {
                final int n = path.size();
                if (n < 1) continue;
                if (filterByCTpos && path.getFrame() != currentFrame) continue;

                final PathScreenData pathData = new PathScreenData(n);
                final boolean customColor = renderingOptions.displayCustomPathColors && path.hasCustomColor();
                final boolean selected = path.isSelected();
                Color color = SNTPrefs.deselectedPathColor();
                if (selected && !customColor) color = SNTPrefs.selectedPathColor();
                else if (customColor) color = path.getColor(); // never null when hasCustomColor() true
                final boolean hasNodeColors = path.hasNodeColors();

                // Hoist renderingOptions getters: avoid repeated virtual calls per node
                final double minR = renderingOptions.getMinThickness() / 2.0;
                final double maxR = renderingOptions.getMaxThickness() / 2.0;

                // Path.nodes is an unsynchronized list that the EDT may shrink (edit mode) while this
                // runs on the painter thread: if that happens skip the path. The edit triggers a
                // cache invalidation, so the next frame is rebuilt from consistent data
                boolean raced = false;
                for (int i = 0; i < n; i++) {
                    final Path.PathNode node;
                    try {
                        node = path.getNode(i);
                    } catch (final IndexOutOfBoundsException | java.util.ConcurrentModificationException ex) {
                        raced = true;
                        break;
                    }

                    worldCoords[0] = node.x + offX;
                    worldCoords[1] = node.y + offY;
                    worldCoords[2] = node.z + offZ;

                    viewerTransform.apply(worldCoords, viewerCoords);

                    final double pf = dCam / (dCam + viewerCoords[2]);
                    pathData.screenX[i] = centerX + (viewerCoords[0] - centerX) * pf;
                    pathData.screenY[i] = centerY + (viewerCoords[1] - centerY) * pf;
                    pathData.worldZ[i] = worldCoords[2];
                    pathData.viewerZ[i] = viewerCoords[2]; // screen-space Z for slab clipping

                    final double r = renderingOptions.isUsePathRadius() && node.getRadius() > 0
                            ? node.getRadius() : minR;
                    // Selected paths render ~50% thicker, so selection stays legible even when
                    // color alone is a weak cue (thin paths, colorblind-unfriendly palettes, etc.)
                    final double selectedBoost = selected ? 1.5 : 1.0;
                    pathData.screenRadius[i] = Math.max(0.5,
                            Math.min(r * renderingOptions.getThicknessMultiplier() * selectedBoost, maxR) * avgScale * pf);

                    final Color nodeColor = hasNodeColors ? node.getColor() : null;
                    pathData.colors[i] = dimmedOrSame(path, (nodeColor != null) ? nodeColor : color);
                    pathData.visible[i] = isOnScreen(pathData.screenX[i], pathData.screenY[i]);
                }

                if (raced) continue;

                // Pre-build SegmentData for each valid segment to avoid per-frame allocation
                for (int i = 0; i < pathData.size - 1; i++) {
                    if (!pathData.visible[i] && !pathData.visible[i + 1]) continue;
                    final double dx = pathData.screenX[i + 1] - pathData.screenX[i];
                    final double dy = pathData.screenY[i + 1] - pathData.screenY[i];
                    if (dx * dx + dy * dy < 0.25) continue; // sub-pixel
                    final SegmentData seg = new SegmentData();
                    seg.x1 = pathData.screenX[i];     seg.y1 = pathData.screenY[i];
                    seg.x2 = pathData.screenX[i + 1]; seg.y2 = pathData.screenY[i + 1];
                    seg.r1 = pathData.screenRadius[i]; seg.r2 = pathData.screenRadius[i + 1];
                    seg.worldZ1 = pathData.worldZ[i];  seg.worldZ2 = pathData.worldZ[i + 1];
                    seg.viewerZ1 = pathData.viewerZ[i]; seg.viewerZ2 = pathData.viewerZ[i + 1];
                    seg.color1 = pathData.colors[i];   seg.color2 = pathData.colors[i + 1];
                    pathData.segments[i] = seg;
                }

                // Connector from this path's first node to its parent's branch point (if any). A
                // forked child's own node list never includes the parent's branch node, so without
                // this virtual segment the fork looks disconnected in the overlay. See 
                // Path#drawPathAsPoints()'s treatment of the branch point as a "virtual previous
                // node" for the 2D canvas (InteractiveTracerCanvas).
                final PointInImage branchPoint = path.getBranchPoint();
                if (branchPoint != null) {
                    // Must use the same scene offset as the path's own nodes above, or the connector
                    // stays behind while the rest of the (offset) path moves, visibly detaching forks
                    worldCoords[0] = branchPoint.x + offX;
                    worldCoords[1] = branchPoint.y + offY;
                    worldCoords[2] = branchPoint.z + offZ;
                    viewerTransform.apply(worldCoords, viewerCoords);
                    final double bpf = dCam / (dCam + viewerCoords[2]);
                    final double bx = centerX + (viewerCoords[0] - centerX) * bpf;
                    final double by = centerY + (viewerCoords[1] - centerY) * bpf;
                    if (isOnScreen(bx, by) || pathData.visible[0]) {
                        final double dx = pathData.screenX[0] - bx;
                        final double dy = pathData.screenY[0] - by;
                        if (dx * dx + dy * dy >= 0.25) { // skip sub-pixel, same threshold as intra-path segments
                            final SegmentData seg = new SegmentData();
                            seg.x1 = bx; seg.y1 = by;
                            seg.x2 = pathData.screenX[0]; seg.y2 = pathData.screenY[0];
                            seg.r1 = pathData.screenRadius[0]; seg.r2 = pathData.screenRadius[0];
                            seg.worldZ1 = worldCoords[2]; seg.worldZ2 = pathData.worldZ[0];
                            seg.viewerZ1 = viewerCoords[2]; seg.viewerZ2 = pathData.viewerZ[0];
                            seg.color1 = pathData.colors[0]; seg.color2 = pathData.colors[0];
                            pathData.branchConnector = seg;
                        }
                    }
                }

                data.paths.add(pathData);
                data.byPath.put(path, pathData);
            }

            data.buildBatches();
            rebuildHaloSegments(data);
            return data;
        }



        /**
         * Draws a batch of pre-grouped segments in a single pass.
         * <p>
         * When {@link PathRenderingOptions#isDisplayRadii()} is {@code false}, uses
         * Java2D {@link java.awt.BasicStroke} line rendering: no frustum geometry.
         * <p>
         * When {@code true}: uniform segments are batched into a single
         * {@link Path2D} fill; gradient segments drawn inline. Caps are deduplicated
         * (each internal node drawn once, not twice) and skipped below 1.5 px radius.
         * <p>
         * Clipping is applied here (clip position changes independently of transform).
         */
        private void drawBatch(final Graphics2D g2d, final Color batchColor,
                               final List<SegmentData> segments,
                               final boolean doClip, final double[] clipPos, final float clipDist) {
            if (segments.isEmpty()) return;

            // Slab clipping via viewer-space Z: segments whose viewer-Z puts them
            // outside [−nearClip, farClip] are hidden by BVV's volume renderer, so we
            // match exactly the same range. World-space slabZMin/Max are only used for
            // the coarse tree-level bounding-box cull in isTreePotentiallyVisible.
            final boolean doSlabClip = renderingOptions.isClipPathsToSlab(); // path-specific flag
            final double slabNear = doSlabClip ? -nearClip : Double.NEGATIVE_INFINITY;
            final double slabFar  = doSlabClip ?  farClip  : Double.POSITIVE_INFINITY;

            // Fast path: BasicStroke lines
            if (!renderingOptions.isDisplayRadii()) {
                // Stroke width = average of all segment radii in this batch, doubled.
                // A single stroke per batch minimises setStroke() calls.
                double totalR = 0;
                int count = 0;
                for (final SegmentData seg : segments) {
                    if (doClip && Math.abs(seg.worldZ1 - clipPos[2]) > clipDist
                            && Math.abs(seg.worldZ2 - clipPos[2]) > clipDist) continue;
                    if (doSlabClip && seg.viewerZ1 > slabFar  && seg.viewerZ2 > slabFar)  continue;
                    if (doSlabClip && seg.viewerZ1 < slabNear && seg.viewerZ2 < slabNear) continue;
                    totalR += seg.r1 + seg.r2;
                    count += 2;
                }
                final float strokeW = count > 0 ? (float) Math.max(0.5, totalR / count * 2.0) : 1f;
                g2d.setStroke(new java.awt.BasicStroke(strokeW,
                        java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND));
                g2d.setColor(batchColor);
                batchPath.reset();
                for (final SegmentData seg : segments) {
                    if (doClip && Math.abs(seg.worldZ1 - clipPos[2]) > clipDist
                            && Math.abs(seg.worldZ2 - clipPos[2]) > clipDist) continue;
                    if (doSlabClip && seg.viewerZ1 > slabFar  && seg.viewerZ2 > slabFar)  continue;
                    if (doSlabClip && seg.viewerZ1 < slabNear && seg.viewerZ2 < slabNear) continue;
                    if (isOffscreen(seg)) continue;
                    batchPath.moveTo(seg.x1, seg.y1);
                    batchPath.lineTo(seg.x2, seg.y2);
                }
                g2d.draw(batchPath);
                return;
            }

            // Frustum path: tapered tube with per-node radii
            // Single-pass: accumulate uniform segs, draw gradients inline.
            // Caps: deduplicated via a small set; each node position drawn once.
            // Caps below 1.5 px radius are skipped (frustum fill covers the joint).
            batchPath.reset();
            boolean hasUniform = false;
            // Use a simple long-key set to avoid allocating Point2D objects:
            // encode (x, y) as a single long, sufficient for pixel-level dedup.
            final java.util.HashSet<Long> drawnCaps = new java.util.HashSet<>();
            g2d.setColor(batchColor);

            for (final SegmentData seg : segments) {
                if (doClip && Math.abs(seg.worldZ1 - clipPos[2]) > clipDist
                        && Math.abs(seg.worldZ2 - clipPos[2]) > clipDist) continue;
                if (doSlabClip && seg.viewerZ1 > slabFar  && seg.viewerZ2 > slabFar)  continue;
                if (doSlabClip && seg.viewerZ1 < slabNear && seg.viewerZ2 < slabNear) continue;
                if (isOffscreen(seg)) continue;
                if (seg.color1.equals(seg.color2)) {
                    addFrustumToPath(batchPath, seg);
                    hasUniform = true;
                    // Queue caps for deduped draw after fill
                } else {
                    drawGradientFrustum(g2d, seg);
                    // Draw caps for gradient seg immediately (different colors)
                    drawCap(g2d, seg.x1, seg.y1, seg.r1, seg.color1, drawnCaps);
                    drawCap(g2d, seg.x2, seg.y2, seg.r2, seg.color2, drawnCaps);
                    g2d.setColor(batchColor);
                }
            }

            if (hasUniform) {
                g2d.setColor(batchColor);
                g2d.fill(batchPath);
                // Deduplicated caps for uniform segments
                for (final SegmentData seg : segments) {
                    if (!seg.color1.equals(seg.color2)) continue;
                    if (isOffscreen(seg)) continue;
                    if (doClip && Math.abs(seg.worldZ1 - clipPos[2]) > clipDist
                            && Math.abs(seg.worldZ2 - clipPos[2]) > clipDist) continue;
                    if (doSlabClip && seg.viewerZ1 > slabFar  && seg.viewerZ2 > slabFar)  continue;
                    if (doSlabClip && seg.viewerZ1 < slabNear && seg.viewerZ2 < slabNear) continue;
                    drawCap(g2d, seg.x1, seg.y1, seg.r1, batchColor, drawnCaps);
                    drawCap(g2d, seg.x2, seg.y2, seg.r2, batchColor, drawnCaps);
                }
            }
        }

        /**
         * Draws a single circular cap, deduplicated by pixel position and skipping
         * radii below 1.5 px (frustum fill visually covers the joint at that scale).
         */
        private void drawCap(final Graphics2D g2d, final double cx, final double cy,
                             final double r, final Color color,
                             final java.util.HashSet<Long> drawn) {
            if (moving || r < 1.5) return; // skip sub-pixel caps (#2), and all caps while the view moves
            // Encode pixel position as long key for dedup (#1)
            final long key = (Math.round(cx) << 20) ^ Math.round(cy);
            if (!drawn.add(key)) return; // already drawn at this pixel
            g2d.setColor(color);
            final int d = (int) Math.round(2 * r);
            g2d.fillOval((int) Math.round(cx - r), (int) Math.round(cy - r), d, d);
        }

        private void addFrustumToPath(final Path2D.Double path, final SegmentData seg) {
            final double dx = seg.x2 - seg.x1;
            final double dy = seg.y2 - seg.y1;
            final double length = Math.sqrt(dx * dx + dy * dy);
            if (length < 0.1) return;

            final double perpX = -dy / length;
            final double perpY = dx / length;

            // Four corners of frustum
            final double x1a = seg.x1 + perpX * seg.r1;
            final double y1a = seg.y1 + perpY * seg.r1;
            final double x1b = seg.x1 - perpX * seg.r1;
            final double y1b = seg.y1 - perpY * seg.r1;
            final double x2a = seg.x2 + perpX * seg.r2;
            final double y2a = seg.y2 + perpY * seg.r2;
            final double x2b = seg.x2 - perpX * seg.r2;
            final double y2b = seg.y2 - perpY * seg.r2;

            path.moveTo(x1a, y1a);
            path.lineTo(x2a, y2a);
            path.lineTo(x2b, y2b);
            path.lineTo(x1b, y1b);
            path.closePath();
        }

        private void drawGradientFrustum(final Graphics2D g2d, final SegmentData seg) {
            batchPath.reset();
            addFrustumToPath(batchPath, seg);

            final GradientPaint gradient = new GradientPaint(
                    (float) seg.x1, (float) seg.y1, seg.color1,
                    (float) seg.x2, (float) seg.y2, seg.color2
            );

            final Paint original = g2d.getPaint();
            g2d.setPaint(gradient);
            g2d.fill(batchPath);
            g2d.setPaint(original);
        }

        private double getAverageScale() {
            final double scaleX = Math.sqrt(
                    viewerTransform.get(0, 0) * viewerTransform.get(0, 0) +
                            viewerTransform.get(1, 0) * viewerTransform.get(1, 0) +
                            viewerTransform.get(2, 0) * viewerTransform.get(2, 0)
            );
            final double scaleY = Math.sqrt(
                    viewerTransform.get(0, 1) * viewerTransform.get(0, 1) +
                            viewerTransform.get(1, 1) * viewerTransform.get(1, 1) +
                            viewerTransform.get(2, 1) * viewerTransform.get(2, 1)
            );
            return (scaleX + scaleY) / 2.0;
        }

        /** A path node found by {@link #nearestNode} */
        record NodeHit(Path path, int index, double distPx) {}

        // Screen-space distance within which two nodes are considered equally close, in which case the one
        // nearer the camera wins
        private static final double NODE_TIE_TOLERANCE_PX = 3;

        /**
         * Finds the node of the rendered paths closest to a screen position. Projects nodes exactly as the
         * renderer does (perspective included), but does not rely on the painter thread's cached screen data,
         * so it is safe to call from the EDT
         *
         * @param screenX x coordinate in viewer-display pixels
         * @param screenY y coordinate in viewer-display pixels
         * @param maxPx   maximum accepted distance, in screen pixels
         * @param accept  filters the paths to be considered
         * @param sticky  a node (e.g., the previous result) that is favored, so that the result does not flicker
         *                between nodes that are almost equidistant from the cursor. Null for none
         * @param stickyBonusPx the distance (pixels) subtracted from the distance of {@code sticky}
         * @return the closest node, or null if none is within {@code maxPx}
         */
        NodeHit nearestNode(final int screenX, final int screenY, final double maxPx,
                            final java.util.function.Predicate<Path> accept, final NodeHit sticky,
                            final double stickyBonusPx) {
            if (hide) return null;
            final Collection<Tree> snapshot = trees; // swapped, never mutated, by updatePaths()
            final AffineTransform3D t = new AffineTransform3D();
            viewerPanel.getViewerTransform(t);
            final double cx = viewerPanel.getDisplayWidth() / 2.0;
            final double cy = viewerPanel.getDisplayHeight() / 2.0;
            final SNTPoint off = renderingOptions.pathOffset;
            final double offX = (off != null) ? off.getX() : 0;
            final double offY = (off != null) ? off.getY() : 0;
            final double offZ = (off != null) ? off.getZ() : 0;
            final boolean filterByCTpos = viewer.snt != null && viewer.snt.isShowOnlyActiveCTposPaths();
            final int currentFrame = viewerPanel.getCurrentTimepoint() + 1; // Path#getFrame() is 1-based
            final double maxSq = maxPx * maxPx;
            final double[] w = new double[3];
            final double[] v = new double[3];
            Path bestPath = null;
            int bestIdx = -1;
            double bestDist = Double.MAX_VALUE;
            double bestEff = Double.MAX_VALUE; // distance after the bonus of the sticky node
            double bestZ = Double.MAX_VALUE;
            for (final Tree tree : snapshot) {
                for (final Path path : tree.list()) {
                    if (!path.isActiveVersion() || (filterByCTpos && path.getFrame() != currentFrame)
                            || !accept.test(path)) continue;
                    final int n = path.size();
                    for (int i = 0; i < n; i++) {
                        final Path.PathNode node;
                        try {
                            node = path.getNode(i);
                        } catch (final IndexOutOfBoundsException | ConcurrentModificationException ex) {
                            break; // path being edited: skip it
                        }
                        w[0] = node.x + offX;
                        w[1] = node.y + offY;
                        w[2] = node.z + offZ;
                        t.apply(w, v);
                        final double denom = dCam + v[2];
                        if (denom <= 0) continue; // behind the camera
                        final double pf = dCam / denom;
                        final double dx = cx + (v[0] - cx) * pf - screenX;
                        final double dy = cy + (v[1] - cy) * pf - screenY;
                        final double d2 = dx * dx + dy * dy;
                        if (d2 > maxSq) continue;
                        final double dist = Math.sqrt(d2);
                        final double eff = (sticky != null && path == sticky.path() && i == sticky.index())
                                ? dist - stickyBonusPx : dist;
                        final boolean tie = Math.abs(eff - bestEff) <= NODE_TIE_TOLERANCE_PX;
                        if (bestPath == null || (tie ? v[2] < bestZ : eff < bestEff)) {
                            bestPath = path;
                            bestIdx = i;
                            bestDist = dist;
                            bestEff = eff;
                            bestZ = v[2];
                        }
                    }
                }
            }
            return (bestPath == null) ? null : new NodeHit(bestPath, bestIdx, bestDist);
        }

        // Paths drawn dimmed, e.g., those that cannot be connected to in the editor's 'Quick Connect'.
        // Identity set that is replaced, never mutated. Fitted copies must be listed explicitly
        private volatile Set<Path> dimmedPaths = Collections.newSetFromMap(new IdentityHashMap<>());
        private static final double DIMMED_ALPHA_PERCENT = 20;

        private Color dimmedOrSame(final Path path, final Color c) {
            if (c == null || !dimmedPaths.contains(path)) return c;
            return SNTColor.alphaColor(c, DIMMED_ALPHA_PERCENT * c.getAlpha() / 255d);
        }

        /**
         * Draws the specified paths dimmed (translucent)
         *
         * @param paths the paths (as rendered: the fitted copy of a path displayed as fitted), or null/empty to
         *              restore the regular colors
         */
        void setDimmedPaths(final Collection<Path> paths) {
            final Set<Path> previous = dimmedPaths;
            final Set<Path> next = Collections.newSetFromMap(new IdentityHashMap<>());
            if (paths != null) next.addAll(paths);
            dimmedPaths = next;
            for (final Tree tree : trees) {
                if (tree.list().stream().anyMatch(p -> previous.contains(p) || next.contains(p))) recolor(tree);
            }
            viewerPanel.requestRepaint();
        }

        private boolean isOnScreen(final double x, final double y) {
            final double margin = 100.0;
            return x >= -margin && y >= -margin &&
                    x <= canvasWidth + margin && y <= canvasHeight + margin;
        }

        private boolean transformEquals(final AffineTransform3D a, final AffineTransform3D b) {
            for (int i = 0; i < 3; i++) {
                for (int j = 0; j < 4; j++) {
                    if (Math.abs(a.get(i, j) - b.get(i, j)) > 1e-9) return false;
                }
            }
            return true;
        }

        /** Requests a full-quality repaint shortly after the last frame in which the view moved */
        private void scheduleSettleRepaint() {
            if (settleTimer == null) {
                settleTimer = new javax.swing.Timer(200, e -> viewerPanel.requestRepaint());
                settleTimer.setRepeats(false);
            }
            settleTimer.restart();
        }

        /** Whether {@code seg} (including its radius) lies entirely outside the canvas */
        private boolean isOffscreen(final SegmentData seg) {
            final double m = Math.max(seg.r1, seg.r2) + 1;
            return Math.max(seg.x1, seg.x2) + m < 0 || Math.min(seg.x1, seg.x2) - m > canvasWidth
                    || Math.max(seg.y1, seg.y2) + m < 0 || Math.min(seg.y1, seg.y2) - m > canvasHeight;
        }

        private Graphics2D setupGraphics(final Graphics g) {
            final Graphics2D g2d = (Graphics2D) g.create();
            g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
                    moving ? RenderingHints.VALUE_ANTIALIAS_OFF : RenderingHints.VALUE_ANTIALIAS_ON);
            g2d.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
            if (renderingOptions.getTransparency() < 1.0f) {
                g2d.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER,
                        renderingOptions.getTransparency()));
            }
            return g2d;
        }

        @Override
        public void setCanvasSize(final int width, final int height) {
            if (width != canvasWidth || height != canvasHeight) {
                invalidateCache();
            }
        }

        // === DATA CLASSES ===

        /**
         * Pre-computed screen data for a whole tree, including pre-batched segments
         * grouped by color. Batching is done once on cache-miss so per-frame drawing
         * requires no HashMap/ArrayList/SegmentData allocation.
         */
        private static class TreeScreenData {
            final List<PathScreenData> paths = new ArrayList<>();
            /** Looks up a path's cached screen data by identity; used by {@link OverlayRenderer#recolor}
             *  to patch color/thickness for a selection change without recomputing geometry. */
            final Map<Path, PathScreenData> byPath = new IdentityHashMap<>();
            /** Pre-batched segments keyed by color. Populated by buildBatches(). */
            final Map<Color, List<SegmentData>> batches = new LinkedHashMap<>();
            /** Outline segments for selected path(s), drawn before {@link #batches}; see
             *  {@link OverlayRenderer#rebuildHaloSegments(TreeScreenData)}. */
            final List<SegmentData> haloSegments = new ArrayList<>();
            boolean batchesBuilt = false;
            /** Cached screen-space visibility: avoids re-projecting 8 bbox corners on cache-hit frames. */
            boolean visible = true;
            /** Structural signature this entry was computed from; see {@code structuralFingerprint()}. */
            long structuralFingerprint;

            void buildBatches() {
                batches.clear();
                for (final PathScreenData p : paths) {
                    for (int i = 0; i < p.size - 1; i++) {
                        final SegmentData seg = p.segments[i];
                        if (seg == null) continue; // sub-pixel or off-screen, pre-filtered
                        batches.computeIfAbsent(seg.color1, k -> new ArrayList<>()).add(seg);
                    }
                    if (p.branchConnector != null) {
                        batches.computeIfAbsent(p.branchConnector.color1, k -> new ArrayList<>()).add(p.branchConnector);
                    }
                }
                batchesBuilt = true;
            }
        }

        private static class PathScreenData {
            final int size;
            final double[] screenX;
            final double[] screenY;
            final double[] worldZ;
            final double[] viewerZ; // screen-space Z (viewerCoords[2]) for slab clipping
            final double[] screenRadius;
            final Color[] colors;
            final boolean[] visible;
            /** Pre-built segment objects, null for sub-pixel/off-screen segments. */
            final SegmentData[] segments;
            /** Virtual connector from this path's first node to its parent's branch point (see
             *  {@link Path#getBranchPoint()}), or null if this is a primary path (no parent) or the
             *  connector was sub-pixel/off-screen. Not part of {@link #segments} since it isn't
             *  between two of this path's own nodes. */
            SegmentData branchConnector;

            PathScreenData(int size) {
                this.size = size;
                this.screenX = new double[size];
                this.screenY = new double[size];
                this.worldZ = new double[size];
                this.viewerZ = new double[size];
                this.screenRadius = new double[size];
                this.colors = new Color[size];
                this.visible = new boolean[size];
                this.segments = new SegmentData[Math.max(0, size - 1)];
            }
        }

        private static class SegmentData {
            double x1, y1, x2, y2;
            double r1, r2;
            double worldZ1, worldZ2; // retained for cursor Z-clipping in drawBatch
            double viewerZ1, viewerZ2; // screen-space Z for slab clipping vs nearClip/farClip
            Color color1, color2;
        }
    }

    /** Actions for BVV GUI components. */
    private class BvvActions extends Actions {
        private final BigVolumeViewer bvv;

        BvvActions(final BigVolumeViewer bvv) {
            this.bvv = bvv;
        }

        Action importAction() {
            return new AbstractAction("Import Reconstructions...", IconFactory.menuIcon(IconFactory.GLYPH.IMPORT)) {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    final File[] files = getGuiUtils().getReconstructionFiles(getDefaultDir());
                    if (files == null || files.length == 0) return;
                    setDefaultDir(files[0]);
                    add(files); // delegates to SwingWorker with progress bar
                }
            };
        }

        Action PathRenderingOptionsAction() {
            return new AbstractAction("Path Rendering Options", IconFactory.buttonIcon(IconFactory.GLYPH.SLIDERS, 1f)) {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    final HashMap<String, Object> inputs = new HashMap<>();
                    inputs.put("bvv", Bvv.this);
                    SNTUtils.getContext().getService(CommandService.class).run(BvvRenderingOptionsCmd.class, true, inputs);
                }
            };
        }

        /**
         * Places a marker at the current mouse position in world coordinates.
         * Delegates to {@link BookmarkManager#add(double, double, double)}.
         * Wired to the {@code M} key in the BVV viewer.
         */
        Action addMarkerAction() {
            return new AbstractAction("Add Marker") {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    final double[] pos = getClickedPosition((java.awt.Point) null);
                    if (pos != null) placeMarker(pos); // warning message if null
                }
            };
        }

        /**
         * Manually propagates each group leader's current transform to its followers.
         * Use this when live sync is disabled or when GPU lag makes live sync impractical.
         */
        Action saveTransformAction(final List<BvvMultiSource> multiSources) {
            return new AbstractAction("Save Transform", IconFactory.menuIcon(IconFactory.GLYPH.EXPORT)) {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    final BvvMultiSource target = chooseMultiSource("Save transform of:");
                    if (target == null) return;
                    final File file = getGuiUtils().getSaveFile("Save Transform...",
                            new File(getDefaultDir(), "transform.xml"), "xml");
                    if (file == null) return;
                    setDefaultDir(file);
                    final AffineTransform3D t = new AffineTransform3D();
                    target.getLeaderTransform(t);
                    try {
                        final org.jdom2.Element root = new org.jdom2.Element("SNTTransforms");
                        root.setAttribute("version", "1");
                        final org.jdom2.Element manualT = new org.jdom2.Element("ManualTransformation");
                        manualT.setAttribute("group", multiSourceName(target, multiSources));
                        final StringBuilder sb = new StringBuilder();
                        for (int r = 0; r < 3; r++)
                            for (int c = 0; c < 4; c++) {
                                if (!sb.isEmpty()) sb.append(' ');
                                sb.append(t.get(r, c));
                            }
                        manualT.addContent(new org.jdom2.Element("affine").setText(sb.toString()));
                        root.addContent(manualT);
                        ViewerSettingsUtils.writeXml(new org.jdom2.Document(root),
                                file.getName().endsWith(".xml") ? file : new File(file.getAbsolutePath() + ".xml"));
                        bvv.getViewer().showMessage("Transform saved: " + file.getName());
                    } catch (final Exception ex) {
                        getGuiUtils().error("Could not save transform: " + ex.getMessage());
                    }
                }
            };
        }

        Action loadTransformAction(final List<BvvMultiSource> multiSources) {
            return new AbstractAction("Load Transform", IconFactory.menuIcon(IconFactory.GLYPH.IMPORT)) {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    if (multiSources.isEmpty()) {
                        getGuiUtils().error("No grouped sources available to apply a transform to.");
                        return;
                    }
                    final File file = getGuiUtils().getFile(new File(getDefaultDir(), ".xml"), "xml");
                    if (file == null) return;
                    try {
                        applyTransformFile(file, multiSources);
                        setDefaultDir(file);
                    } catch (final Exception ex) {
                        getGuiUtils().error("Could not load transform: " + ex.getMessage());
                    }
                }
            };
        }

        private boolean applyTransformFile(final File file, final List<BvvMultiSource> multiSources) throws JDOMException, IOException {
            final org.jdom2.Element root = ViewerSettingsUtils.readXml(file).getRootElement();
            if (!"SNTTransforms".equals(root.getName()))
                throw new IllegalArgumentException("Not a valid SNT transform file.");
            final org.jdom2.Element manualT = root.getChild("ManualTransformation");
            if (manualT == null)
                throw new IllegalArgumentException("Missing <ManualTransformation> element.");
            // Parse affine matrix
            final String[] vals = manualT.getChildText("affine").trim().split("\\s+");
            if (vals.length != 12)
                throw new IllegalArgumentException("Expected 12 affine values, got " + vals.length);
            final AffineTransform3D t = new AffineTransform3D();
            for (int r = 0; r < 3; r++)
                for (int c = 0; c < 4; c++)
                    t.set(Double.parseDouble(vals[r * 4 + c]), r, c);
            // Choose target group: prefer name match, then ask user
            final String savedGroup = manualT.getAttributeValue("group");
            BvvMultiSource target = multiSources.stream()
                    .filter(ms -> multiSourceName(ms, multiSources).equals(savedGroup))
                    .findFirst().orElse(null);
            if (target == null)
                target = chooseMultiSource("Apply transform to:");
            if (target == null) return false;
            target.applyTransform(t);
            bvv.getViewer().requestRepaint();
            bvv.getViewer().showMessage("Transform loaded: " + file.getName());
            return true;
        }

        /**
         * Applies the manual transform of a chosen moving source to its image data,
         * resamples the result onto the chosen reference source's pixel grid using
         * bilinear interpolation, and writes the output as a 16-bit TIFF file.
         * The export runs on a background thread to keep the UI responsive.
         */
        Action exportTransformedSourceAction(final List<BvvMultiSource> multiSources) {
            return new AbstractAction("Export Transformed Image...", IconFactory.menuIcon(IconFactory.GLYPH.FILE_IMAGE)) {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    if (multiSources.isEmpty()) {
                        getGuiUtils().error("No sources available.");
                        return;
                    }
                    // Choose the moving source (the one carrying the manual transform)
                    final Map<String, BvvMultiSource> choiceMap = multiSourceToChoiceMap(multiSources);
                    if (choiceMap.size()==1) {
                        getGuiUtils().error("There is only one source available.");
                        return;
                    }
                    final String[] choiceKeys = choiceMap.keySet().toArray(new String[0]);
                    final String[] choices = getGuiUtils().getTwoChoices(
                            "Export Registered Image", // title
                            "Fixed image (output will match its dimensions):", choiceKeys, choiceKeys[0], // choice 1
                            "Moving image (to resample and export):", choiceKeys, choiceKeys[choiceKeys.length - 1] // choice 2
                    );
                    if (choices == null) return; // user pressed cancel

                    final BvvMultiSource reference = multiSourceFromChoice(choiceMap, choices[0]);
                    final BvvMultiSource moving = multiSourceFromChoice(choiceMap, choices[1]);

                    // Choose output file
                    final File proposed = new File(getDefaultDir(), String.format("%s_registered_to_%s.tif",
                            SNTUtils.stripExtension(choices[1]),   // moving
                            SNTUtils.stripExtension(choices[0]))); // fixed/reference
                    final File file = getGuiUtils().getSaveFile("Export Transformed Image...", proposed, "tif");
                    if (file == null) return;
                    final String outPath = (file.getName().endsWith(".tif") || file.getName().endsWith(".tiff"))
                            ? file.getAbsolutePath() : file.getAbsolutePath() + ".tif";

                    bvv.getViewer().showMessage("Exporting...");
                    new Thread(() -> {
                        try {
                            exportTransform(moving, reference, outPath);
                            setDefaultDir(file);
                        } catch (final Exception ex) {
                            updateStatus("", 0, 0); // clear progress bar on failure
                            getGuiUtils().error("Export failed: " + ex.getMessage());
                            SNTUtils.error("BVV transform export failed", ex);
                        }
                    }, "BVV-TransformExport").start();
                }
            };
        }

        @SuppressWarnings("unchecked")
        private void exportTransform(final BvvMultiSource moving, final BvvMultiSource reference, final String outPath) throws Exception {
            // Reference grid: dimensions and calibration transform come from the leader.
            // The guard against TB-scale output runs here since it defines the output dimensions.
            final var refSac = reference.getLeader().getSources().getFirst();
            final Source<RealType<?>> refSpim = (Source<RealType<?>>) refSac.getSpimSource();
            final RandomAccessibleInterval<RealType<?>> refRai = refSpim.getSource(0, 0);
            BvvUtils.checkVolumeSize(refRai.dimension(0), refRai.dimension(1), refRai.dimension(2));
            final AffineTransform3D refSrcToWorld = new AffineTransform3D();
            refSpim.getSourceTransform(0, 0, refSrcToWorld);

            // The manual transform is the same for all channels in the group (field sharing).
            // Compute totalT once: maps ref pixels → moving pixels.
            final AffineTransform3D manualT = new AffineTransform3D();
            moving.getLeaderTransform(manualT);
            final var leaderSac = moving.getLeader().getSources().getFirst();
            final Source<RealType<?>> leaderSpim = (Source<RealType<?>>) leaderSac.getSpimSource();
            final AffineTransform3D srcToWorld = new AffineTransform3D();
            leaderSpim.getSourceTransform(0, 0, srcToWorld);
            final AffineTransform3D movingToWorld = new AffineTransform3D();
            movingToWorld.set(manualT);
            movingToWorld.concatenate(srcToWorld);
            // totalT = (manualT ∘ srcToWorld)^{-1} ∘ refSrcToWorld
            final AffineTransform3D totalT = movingToWorld.inverse();
            totalT.concatenate(refSrcToWorld);

            // Resample every channel of the moving group onto the reference grid
            final List<RandomAccessibleInterval<RealType<?>>> channels = new ArrayList<>();
            final int nChannels = moving.getSources().size();
            for (int chIdx = 0; chIdx < nChannels; chIdx++) {
                updateStatus(String.format("Resampling channel %d/%d…", chIdx + 1, nChannels),
                        chIdx, nChannels);
                final var chSource = moving.getSources().get(chIdx);
                final Source<RealType<?>> chSpim = (Source<RealType<?>>) chSource.getSources().getFirst().getSpimSource();
                final RandomAccessibleInterval<RealType<?>> chRai = chSpim.getSource(0, 0);
                @SuppressWarnings({"rawtypes"}) final RealRandomAccessible<RealType<?>> realRai =
                        (RealRandomAccessible<RealType<?>>) RealViews.affine(
                                Views.interpolate((net.imglib2.RandomAccessible) Views.extendZero(
                                        (RandomAccessibleInterval) chRai), new ClampingNLinearInterpolatorFactory()),
                                totalT);
                channels.add(Views.interval(Views.raster(realRai), refRai));
            }
            updateStatus("Writing output…", nChannels - 1, nChannels);

            // Save result. For multichannel output, wrap as ImgPlus with explicit XYZC
            // axis metadata so SCIFIO writes a proper hyperstack rather than treating
            // channels as extra Z slices.
            final net.imglib2.type.numeric.integer.UnsignedShortType outType =
                    new net.imglib2.type.numeric.integer.UnsignedShortType();
            if (channels.size() == 1) {
                ImgUtils.save(channels.getFirst(), outPath, outType);
            } else {
                // Allocate [X, Y, Z, C] output array
                final long[] dims = new long[]{
                        refRai.dimension(0), refRai.dimension(1),
                        refRai.dimension(2), channels.size()};
                final net.imglib2.img.Img<net.imglib2.type.numeric.integer.UnsignedShortType> out =
                        new ArrayImgFactory<>(outType).create(dims);
                // Copy each channel into its slice
                for (int c = 0; c < channels.size(); c++) {
                    final RandomAccessibleInterval<net.imglib2.type.numeric.integer.UnsignedShortType> slice =
                            Views.hyperSlice(out, 3, c);
                    LoopBuilder.setImages(channels.get(c), slice).multiThreaded()
                            .forEachPixel((in, o) -> o.setReal(in.getRealDouble()));
                }
                // Convert to ImagePlus hyperstack and save via ImageJ1's FileSaver,
                // bypassing SCIFIO which misidentifies multi-plane ZC data as RGB.
                final ij.ImagePlus imp = net.imglib2.img.display.imagej.ImageJFunctions.wrapUnsignedShort(out, new File(outPath).getName());
                final ij.ImagePlus hyperstack = ij.plugin.HyperStackConverter.toHyperStack(
                        imp, channels.size(), (int) refRai.dimension(2), 1, "xyzct", "composite");
                new ij.io.FileSaver(hyperstack).saveAsTiff(outPath);
            }
            bvv.getViewer().showMessage("Saved: " + new File(outPath).getName()
                    + (channels.size() > 1 ? " (" + channels.size() + " channels)" : ""));
            updateStatus("", 0, 0); // clear progress bar
        }

        /** Returns the display name of a BvvMultiSource (image title of its leader). */
        private String multiSourceName(final BvvMultiSource ms, final List<BvvMultiSource> all) {
            // Use the source name from the leader's first SourceAndConverter
            final var sacs = ms.getLeader().getSources();
            if (sacs != null && !sacs.isEmpty()) {
                final String name = sacs.getFirst().getSpimSource().getName();
                // Strip " (Ch1)" suffix added by showImagePlusMultiChannel
                return name.replaceAll("\\s*\\(Ch\\d+\\)$", "");
            }
            return "Group " + (all.indexOf(ms) + 1);
        }

        /** Shows a choice dialog for selecting one of the available multi-sources. */
        private BvvMultiSource chooseMultiSource(final String prompt) {
            final Map<String, BvvMultiSource> choiceMap = multiSourceToChoiceMap(multiSources);
            if (choiceMap.size() == 1) return choiceMap.values().iterator().next();
            final String[] choices = choiceMap.keySet().toArray(new String[0]);
            final String chosen = getGuiUtils().getChoice(prompt, "Select Source Group", choices, choices[0]);
            if (chosen == null) return null;
            return choiceMap.get(chosen);
        }

        private Map<String, BvvMultiSource> multiSourceToChoiceMap(final List<BvvMultiSource> sources) {
            assert sources != null;
            final Map<String, BvvMultiSource> choiceMap = new LinkedHashMap<>(); // respect insertion order
            for (final BvvMultiSource source : sources) {
                String name = multiSourceName(source, sources);
                // Guard against duplicate titles: append a counter to keep keys unique
                if (choiceMap.containsKey(name)) {
                    int suffix = 2;
                    while (choiceMap.containsKey(name + " (" + suffix + ")")) suffix++;
                    name = name + " (" + suffix + ")";
                }
                choiceMap.put(name, source);
            }
            return choiceMap;
        }

        private BvvMultiSource multiSourceFromChoice(final Map<String, BvvMultiSource> choiceMap, final String chosen) {
            if (choiceMap == null || chosen == null) return null;
            return choiceMap.get(chosen);
        }


        /**
         * Looks up a named action registered in BVV's keybindings and invokes it.
         * This avoids direct access to package-private fields like {@code bookmarkEditor}.
         */
        @SuppressWarnings("unused")
        private void invokeRegisteredAction(final String actionName, final java.awt.event.ActionEvent e) {
            final javax.swing.Action action = bvv.getViewerFrame().getKeybindings()
                    .getConcatenatedActionMap().get(actionName);
            if (action != null)
                action.actionPerformed(new java.awt.event.ActionEvent(
                        bvv.getViewerFrame(), java.awt.event.ActionEvent.ACTION_PERFORMED, actionName));
            else
                SNTUtils.log("BVV action not found: " + actionName);
        }
    }

}
