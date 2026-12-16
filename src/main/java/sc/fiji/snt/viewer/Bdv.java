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

import bdv.tools.InitializeViewerState;
import bdv.viewer.ViewerFrame;
import mpicbg.spim.data.generic.AbstractSpimData;
import net.imglib2.type.numeric.NumericType;
import sc.fiji.snt.*;
import sc.fiji.snt.gui.CalloutManager;
import sc.fiji.snt.util.BigDataUtils;
import sc.fiji.snt.util.BoundingBox;
import bdv.util.BdvFunctions;
import bdv.util.BdvHandle;
import bdv.util.BdvOptions;
import bdv.util.BdvStackSource;
import bdv.viewer.SourceAndConverter;
import bdv.viewer.ViewerPanel;
import bdv.viewer.animate.SimilarityTransformAnimator;
import ij.ImagePlus;
import net.imagej.ImgPlus;
import net.imagej.axis.Axes;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.RealPoint;
import net.imglib2.realtransform.AffineTransform3D;
import net.imglib2.view.Views;
import net.imglib2.type.NativeType;
import net.imglib2.type.numeric.RealType;
import org.scijava.command.CommandService;
import com.formdev.flatlaf.extras.FlatSVGIcon;
import sc.fiji.snt.gui.GuiUtils;
import sc.fiji.snt.gui.IconFactory;
import sc.fiji.snt.gui.cmds.BdvRenderingOptionsCmd;
import sc.fiji.snt.util.ImpUtils;
import sc.fiji.snt.util.SNTPoint;

import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseEvent;
import java.util.*;
import java.util.List;

/**
 * SNT's BigDataViewer-based 2D slice viewer.
 *
 * <p>Complements {@link Bvv} for images where orthographic 2D slice navigation
 * is preferable over GPU volume rendering. Because BDV uses orthographic
 * projection, cursor coordinates returned by {@link ViewerPanel#getGlobalMouseCoordinates}
 * are unambiguous at the current slice depth, making marker placement more
 * accurate than in BVV.
 *
 * <p>This class extends {@link AbstractBigViewer} and shares tree management,
 * calibration, and bookmark infrastructure with {@link Bvv}.
 *
 * <p>Path and annotation overlays reuse {@link Bvv.PathOverlay} and
 * {@link Bvv.AnnotationOverlay} via the {@link BigViewerPanel} adapter, with
 * {@code dCam = Double.MAX_VALUE} so the perspective factor evaluates to 1.0
 * (orthographic rendering, no foreshortening).
 *
 *<p>Usage (scripting)
 * <pre>
 * bdv = new Bdv()
 * bdv.show(imp)
 * bdv.addTree(tree)
 * bdv.getMarkerManager().toggleViewerPanel()
 * </pre>
 *
 * @author Tiago Ferreira
 * @see Bvv
 * @see AbstractBigViewer
 */
public class Bdv extends AbstractBigViewer {

    static { net.imagej.patcher.LegacyInjector.preinit(); }

    /**
     * Returns the most recently created {@link Bdv} instance, or {@code null}.
     * Convenience accessor for scripts.
     */
    public static Bdv getInstance() {
        return (lastInstance instanceof Bdv b) ? b : null;
    }

    // -- BDV-specific state --

    private BdvHandle bdvHandle;
    private ViewerPanel viewerPanel;
    // Tracks the source last added by displayData(true) (i.e. showSecondaryData()), so a reload
    // replaces it instead of stacking a duplicate: see displayData(boolean)
    private BdvStackSource<?> secondaryLayerSource;

    private final ChannelUnmixingCard unmixingCard = new ChannelUnmixingCard(this); // channel unmixing UI
    // Cards re-added after the unmixing one(s), so that these stay below them (see addUnmixingCard)
    private JComponent sceneControlsCard;
    private JComponent sntControlsCard;

    // Shared overlay infrastructure (same classes as BVV; dCam = MAX_VALUE => orthographic)
    private Bvv.AnnotationOverlay annotationOverlay;

    // Guard so addTransformListener is called only once across reinits
    private boolean sliceClipListenerRegistered = false;

    // Tracing state machine; null if this viewer isn't tethered to an SNT instance
    private Tracer tracer;

    // Grace period added on top of an animated setViewerTransform()'s own duration before a trace click
    // is accepted again; mirrors Bvv's own RECENTER_SETTLE_BUFFER_MS constant/rationale.
    private static final long TRANSFORM_SETTLE_BUFFER_MS = 150;



    /** Creates a standalone BDV viewer (not tethered to an SNT instance). */
    public Bdv() {
        this(null);
    }

    /** Creates a BDV viewer tethered to an SNT instance. */
    public Bdv(final SNT snt) {
        super(snt);
        if (snt != null) {
            if (snt.getUI() != null) snt.getUI().setBdv(this);
            if (renderingOptions != null) {
                // Mirrors Bvv(SNT)'s constructor: without this renderingOptions.displayCustomPathColors stalls
                renderingOptions.displayCustomPathColors = snt.getPrefs().getDisplayCustomPathColors();
            }
        }
    }

    /**
     * Opens an ImagePlus in the BDV viewer.
     *
     * @param imp the image to display
     * @return the BdvStackSource for the displayed image
     */
    public BdvStackSource<?> show(final ImagePlus imp) {
        if (imp == null) throw new IllegalArgumentException("ImagePlus cannot be null");
        cal = new double[]{imp.getCalibration().pixelWidth,
                           imp.getCalibration().pixelHeight,
                           imp.getCalibration().pixelDepth};
        dims = new long[]{imp.getWidth(), imp.getHeight(), Math.max(imp.getNSlices(), 1)};
        calUnit = imp.getCalibration().getUnit();
        final BdvStackSource<?> src;
        if (imp.getNChannels() > 1) {
            // Multichannel: show each channel as a separate BDV source.
            // Passing the full [W,H,C] RAI directly to CalibratedSource treats C as Z.
            BdvStackSource<?> firstSrc = null;
            final List<BdvStackSource<?>> channels = new ArrayList<>();
            for (int c = 1; c <= imp.getNChannels(); c++) {
                final ImagePlus ch = ImpUtils.getChannel(imp, c);
                final BdvOptions chOpts = (firstSrc == null)
                        ? baseOpts()
                        : BdvOptions.options().addTo(bdvHandle);
                final BdvStackSource<?> cs = showCalibratedBdvSource(
                        ImpUtils.toImgPlus(ch), imp.getTitle() + " [C" + c + "]", chOpts, imp.getNFrames());
                channels.add(cs);
                if (firstSrc == null) {
                    firstSrc = cs;
                    if (bdvHandle == null) {
                        bdvHandle = cs.getBdvHandle();
                        viewerPanel = bdvHandle.getViewerPanel();
                        initializeOverlays();
                        initBrightnessOrRestore(viewerPanel.state(), bdvHandle.getConverterSetups(), imp.getTitle(),
                                ViewerSettingsUtils.idOf(imp), imp.getTitle());
                    }
                }
            }
            src = firstSrc;
            addUnmixingCard(channels, imp.getTitle(), null);
        } else {
            src = showCalibratedBdvSource(ImpUtils.toImgPlus(imp), imp.getTitle(), baseOpts(), imp.getNFrames());
            if (bdvHandle == null) {
                bdvHandle = src.getBdvHandle();
                viewerPanel = bdvHandle.getViewerPanel();
                initializeOverlays();
                initBrightnessOrRestore(viewerPanel.state(), bdvHandle.getConverterSetups(), imp.getTitle(),
                                ViewerSettingsUtils.idOf(imp), imp.getTitle());
            }
        }
        return src;
    }

    /**
     * Opens a calibrated ImgPlus in the BDV viewer.
     *
     * @param img the image to display
     * @return the BdvStackSource for the displayed image
     */
    public <T extends RealType<T> & NativeType<T>> BdvStackSource<?> show(final ImgPlus<T> img) {
        if (img == null) throw new IllegalArgumentException("ImgPlus cannot be null");
        // Axis-aware calibration extraction (same convention as BVV)
        final int xDim = img.dimensionIndex(Axes.X);
        final int yDim = img.dimensionIndex(Axes.Y);
        final int zDim = img.dimensionIndex(Axes.Z);
        cal = new double[]{
            xDim >= 0 ? img.averageScale(xDim) : 1.0,
            yDim >= 0 ? img.averageScale(yDim) : 1.0,
            zDim >= 0 ? img.averageScale(zDim) : 1.0
        };
        dims = new long[]{
            xDim >= 0 ? img.dimension(xDim) : img.dimension(0),
            yDim >= 0 ? img.dimension(yDim) : img.dimension(1),
            zDim >= 0 ? img.dimension(zDim) : 1
        };
        if (xDim >= 0) {
            final net.imagej.axis.CalibratedAxis ax = img.axis(xDim);
            if (ax != null && ax.unit() != null && !ax.unit().isBlank())
                calUnit = ax.unit();
        }
        final String title = img.getName() != null ? img.getName() : "Image";
        final int chDim = img.dimensionIndex(Axes.CHANNEL);
        // Only trust the TIME axis if it is the *last* dimension: showCalibratedBdvSource (like BVV's
        // showCalibratedSource) slices the last axis as time, matching the [X, Y, (Z), T] order ImpUtils/ImageJFunctions
        // produce. An arbitrary caller-supplied ImgPlus with TIME elsewhere in the axis order falls back to treat the
        // data as a static volume rather than risk slicing the wrong axis
        final int timeIdx = img.dimensionIndex(Axes.TIME);
        final int numTimepoints = (timeIdx >= 0 && timeIdx == img.numDimensions() - 1)
                ? (int) img.dimension(timeIdx) : 1;
        BdvStackSource<?> src;
        if (chDim >= 0 && img.dimension(chDim) > 1) {
            // Multichannel: show each channel as a separate BDV source.
            // BdvFunctions.show(ImgPlus) has no ImgPlus-specific overload and falls back
            // to the RAI overload, which treats the channel dim as Z regardless of axis labels.
            BdvStackSource<?> firstSrc = null;
            final List<BdvStackSource<?>> channels = new ArrayList<>();
            final int nC = (int) img.dimension(chDim);
            for (int c = 0; c < nC; c++) {
                final RandomAccessibleInterval<T> ch = Views.hyperSlice(img, chDim, c);
                final BdvOptions chOpts = (firstSrc == null)
                        ? baseOpts().sourceTransform(calToTransform())
                        : BdvOptions.options().addTo(bdvHandle).sourceTransform(calToTransform());
                final BdvStackSource<?> cs = showCalibratedBdvSource(
                        ch, title + " [C" + (c + 1) + "]", chOpts, numTimepoints);
                channels.add(cs);
                if (firstSrc == null) {
                    firstSrc = cs;
                    if (bdvHandle == null) {
                        bdvHandle = cs.getBdvHandle();
                        viewerPanel = bdvHandle.getViewerPanel();
                        initializeOverlays();
                    }
                }
            }
            src = firstSrc;
            addUnmixingCard(channels, title, null);
        } else {
            // Single-channel: wrap in CalibratedSource so unit propagates to scale bar
            src = showCalibratedBdvSource(img, title, baseOpts(), numTimepoints);
        }
        // Single-channel path init (multichannel handles this inside the loop above)
        if (bdvHandle == null) {
            bdvHandle = src.getBdvHandle();
            viewerPanel = bdvHandle.getViewerPanel();
            initializeOverlays();
        }
        return src;
    }

    /**
     * Opens a 3D RAI with explicit calibration in the BDV viewer.
     *
     * @param rai         the 3D volume
     * @param calibration voxel sizes [x, y, z]
     * @return the BdvStackSource for the displayed image
     */
    public <T extends RealType<T> & NativeType<T>> BdvStackSource<?> show(
            final RandomAccessibleInterval<T> rai, final double... calibration) {
        cal = (calibration == null || calibration.length == 0)
                ? new double[]{1, 1, 1} : calibration;
        dims = new long[]{rai.dimension(0), rai.dimension(1),
                          rai.numDimensions() > 2 ? rai.dimension(2) : 1};
        final BdvStackSource<?> src = showCalibratedBdvSource(rai, "Image", baseOpts(), 1);
        if (bdvHandle == null) {
            bdvHandle = src.getBdvHandle();
            viewerPanel = bdvHandle.getViewerPanel();
            initializeOverlays();
        }
        return src;
    }

    /**
     * Displays the main tracing data from the associated SNT instance. This method is only available for BDV
     * instances that are tethered to an SNT instance.
     *
     * @throws IllegalArgumentException if this is a standalone viewer or no valid image data is available
     */
    @Override
    public void showLoadedData() {
        displayData(false);
    }

    /**
     * Displays the secondary tracing data from the associated SNT instance. This method is only available for BDV
     * instances that are tethered to an SNT instance.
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
            secondaryLayerSource.removeFromBdv();
            secondaryLayerSource = null;
        }
        updateSecondaryLayerIndicator();
    }

    @Override
    public void updateSecondaryLayerIndicator() {
        if (secondaryLayerIndicator == null) return;
        final boolean active = snt != null && snt.isTracingOnSecondaryImageActive();
        final Runnable update = () -> secondaryLayerIndicator.setSelected(active);
        if (SwingUtilities.isEventDispatchThread()) update.run(); else SwingUtilities.invokeLater(update);
    }

    /**
     * Shared implementation of {@link #showLoadedData()} and {@link #showSecondaryData()}. Mirrors
     * {@code Bvv#displayData(boolean)}: pulls the requested data straight from the tethered {@link SNT} instance,
     * labels it consistently with BVV's equivalent, and lets BDV's own auto-brightness
     * ({@link InitializeViewerState#initBrightness}) pick a sensible display range rather than replicating BVV's
     * manual min/max-from-statistics approach BDV's other {@code show(...)} overloads already establish that convention
     */
    private void displayData(final boolean secondary) {
        if (snt == null)
            throw new IllegalArgumentException("This function is only available in snt-aware Bdv instances");
        if (!snt.accessToValidImageData()) throw new IllegalArgumentException("No valid image data available");

        if (secondary && secondaryLayerSource != null) {
            // BdvOptions.addTo() always adds a new source, it never replaces an existing one, so a
            // reload (e.g., after the secondary layer is flushed and re-loaded) would otherwise stack
            // a duplicate "Secondary layer" source on top of the stale one. Remove it first instead
            secondaryLayerSource.removeFromBdv();
            secondaryLayerSource = null;
        }
        final RandomAccessibleInterval<?> data = secondary ? snt.getSecondaryData() : snt.getLoadedData();
        cal = new double[]{snt.getPixelWidth(), snt.getPixelHeight(), snt.getPixelDepth()};
        dims = new long[]{data.dimension(0), data.dimension(1), data.dimension(2)};
        calUnit = BoundingBox.sanitizedUnit(snt.getSpacingUnits());
        final String label = String.format("Tracing Data (%s): C%d, T%d",
                (secondary) ? "Secondary layer" : "Main image", snt.getChannel(), snt.getFrame());
        final BdvOptions opts = (bdvHandle == null) ? baseOpts() : BdvOptions.options().addTo(bdvHandle);
        final BdvStackSource<?> src = showCalibratedBdvSource(data, label, opts, 1);
        if (secondary) secondaryLayerSource = src;
        if (bdvHandle == null) {
            bdvHandle = src.getBdvHandle();
            viewerPanel = bdvHandle.getViewerPanel();
            initializeOverlays();
        }
        final ImagePlus tracedImp = snt.getImagePlus();
        initBrightnessOrRestore(viewerPanel.state(), bdvHandle.getConverterSetups(),
                (tracedImp == null) ? null : tracedImp.getTitle(),
                (tracedImp == null) ? null : ViewerSettingsUtils.idOf(tracedImp), label);
    }

    /**
     * Opens a SpimData dataset (HDF5/N5/Zarr/IMS/OME-TIFF via XML) in the BDV viewer.
     * Populates {@link #cal}, {@link #dims}, and {@link #calUnit} from the first setup's
     * metadata so that calibration is available for tree/marker rendering.
     *
     * @param spimData the dataset to display
     * @return list of BdvStackSources, one per setup, in setup order
     */
    public List<BdvStackSource<?>> show(final AbstractSpimData<?> spimData) {
        final BdvOptions opts = (bdvHandle == null)
                ? baseOpts()
                : BdvOptions.options().addTo(bdvHandle);
        final List<BdvStackSource<?>> sources = BdvFunctions.show(spimData, opts);
        if (sources.isEmpty()) return sources;

        if (dims == null || cal == null) {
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
            } catch (final Exception ignored) {} // never break rendering for a metadata hiccup
        }

        if (bdvHandle == null) {
            bdvHandle = sources.getFirst().getBdvHandle();
            viewerPanel = bdvHandle.getViewerPanel();
            initializeOverlays();
        }
        restoreSidecarSettings(viewerPanel.state(), bdvHandle.getConverterSetups());
        addUnmixingCard(sources, datasetName(sources, spimData), spimData);
        return sources;
    }

    /**
     * Adds a Channel Unmixing card for images with 2+ channels. Called after the viewer is initialized, so that the
     * card panel exists
     */
    private void addUnmixingCard(final List<BdvStackSource<?>> channels, final String name,
                                 final Object dataset) {
        if (channels.size() < 2 || bdvHandle == null) return;
        final String title = unmixingCard.uniqueTitle(name);
        final ChannelGroup group = new BdvChannelGroup(channels);
        SwingUtilities.invokeLater(() -> {
            final bdv.ui.CardPanel cp = bdvHandle.getCardPanel();
            if (cp == null) return;
            final JPanel unmixingPanel = unmixingCard.build(group, dataset, new BdvUnmixEngine(this, group));
            cp.addCard(title, unmixingPanel, false);
            // Reorder: keep Scene Controls and SNT Controls after the unmixing card (as in Bvv)
            if (sceneControlsCard != null) {
                cp.removeCard("Scene Controls");
                cp.addCard("Scene Controls", sceneControlsCard, true);
            }
            if (sntControlsCard != null) {
                cp.removeCard("SNT Controls");
                cp.addCard("SNT Controls", sntControlsCard, true);
            }
            readdResolutionLevelsCard(cp);
            // The unmixing card can be wider than Scene Controls: size the card panel for the widest of them
            resizeCardPanelsAsNeeded(sceneControlsCard, unmixingPanel);
        });
    }

    /** Best-effort display name of a dataset: source name (without channel suffix), file name, or generic label */
    private String datasetName(final List<BdvStackSource<?>> sources, final AbstractSpimData<?> spimData) {
        String name = null;
        try {
            name = sources.getFirst().getSources().getFirst().getSpimSource().getName()
                    .replaceAll("\\s*\\(Ch\\d+\\)$", "");
        } catch (final Exception ignored) {
            // fall through to the file name
        }
        if (name == null || name.isBlank()) {
            final String path = datasetPaths.get(spimData);
            if (path != null && !path.isBlank()) name = new java.io.File(path).getName();
        }
        return (name == null || name.isBlank()) ? "Dataset" : name;
    }

    /**
     * Opens a SpimData dataset and records its source file path for later reference
     * (e.g., for export or re-opening). Delegates to {@link #show(AbstractSpimData)}.
     *
     * @param spimData   the dataset to display
     * @param sourcePath the absolute file path from which spimData was loaded; ignored if null or blank
     * @return list of BdvStackSources, one per setup
     */
    public List<BdvStackSource<?>> show(final AbstractSpimData<?> spimData, final String sourcePath) {
        registerDatasetPath(spimData, sourcePath);
        return show(spimData);
    }

    @Override
    protected void showDataset(final Object source, final String path) {
        if (source instanceof AbstractSpimData<?> sd) show(sd, path);
        else if (source instanceof BigDataUtils.N5Sources n5) show(n5, path);
        else throw new IllegalArgumentException("Not a streamable dataset: " + path);
    }

    /**
     * Opens sources loaded from an N5 or OME-Zarr container and records the container path (see
     * {@link #show(AbstractSpimData, String)}).
     *
     * @param n5Sources  the sources to display
     * @param sourcePath the path/URL of the container; ignored if null or blank
     * @return list of BdvStackSources, one per setup
     */
    public List<BdvStackSource<?>> show(final BigDataUtils.N5Sources n5Sources, final String sourcePath) {
        registerDatasetPath(n5Sources, sourcePath);
        return show(n5Sources);
    }

    /**
     * Opens sources loaded from an N5 or OME-Zarr container (see
     * {@link BigDataUtils#resolvePathToSource(String)}). Unlike
     * {@link #show(AbstractSpimData)}, there is no BDV-XML descriptor or
     * {@link AbstractSpimData} involved: sources are built directly from the
     * container's own N5/OME-NGFF metadata via {@code n5-viewer_fiji}.
     *
     * @param n5Sources the sources to display
     * @return list of BdvStackSources, one per setup
     */
    public List<BdvStackSource<?>> show(final BigDataUtils.N5Sources n5Sources) {
        final boolean firstEverSource = bdvHandle == null;
        final List<BdvStackSource<?>> sources = new ArrayList<>();
        for (final SourceAndConverter<?> soc : n5Sources.sources()) {
            // See Bvv's identical fix for multiple channels being displayed across instances
            // NB: Each channel is a separate BdvFunctions.show(...) call, and options *without* addTo(...)
            // always opens a brand new top-level window. Deciding "attach to existing handle" once, before
            // any channel exists, meant bdvHandle was still null for the whole loop on a fresh Bdv, so
            // every channel got its own window instead of being appended to the first one
            final BdvOptions opts = (bdvHandle == null)
                    ? baseOpts()
                    : BdvOptions.options().addTo(bdvHandle);
            final BdvStackSource<?> source = BdvFunctions.show(soc, n5Sources.numTimepoints(), opts);
            sources.add(source);
            if (bdvHandle == null) bdvHandle = source.getBdvHandle(); // subsequent channels attach to this window
        }
        if (sources.isEmpty()) return sources;

        if (dims == null || cal == null) {
            try {
                final var src = sources.getFirst().getSources().getFirst().getSpimSource();
                final var itvl = src.getSource(0, 0);
                dims = new long[]{itvl.dimension(0), itvl.dimension(1), itvl.dimension(2)};
                final var vd = src.getVoxelDimensions();
                if (vd != null) {
                    cal = new double[]{vd.dimension(0), vd.dimension(1), vd.dimension(2)};
                    calUnit = (vd.unit() != null && !vd.unit().isBlank())
                            ? BoundingBox.sanitizedUnit(vd.unit()) : "pixel";
                }
            } catch (final Exception ignored) {} // never break rendering for a metadata hiccup
        }

        // bdvHandle is already set by the loop above, so this checks firstEverSource instead
        // to still fire exactly once, the very first time any source is shown.
        if (firstEverSource) {
            viewerPanel = bdvHandle.getViewerPanel();
            initializeOverlays();
        }
        restoreSidecarSettings(viewerPanel.state(), bdvHandle.getConverterSetups());
        addUnmixingCard(sources, n5Sources.name(), n5Sources);
        return sources;
    }

    @Override
    protected void disposeViewer() {
        SNTUtils.log("BDV: disposing viewer");
        final ViewerFrame frame = getViewerFrame(); // resolved first: unavailable once the frame is disposed
        if (tracer != null) tracer.dispose();
        if (pathOverlay != null) pathOverlay.dispose();
        if (annotationOverlay != null) annotationOverlay.dispose();
        if (viewerPanel != null) viewerPanel.stop(); // BDV's PainterThread is not stopped by dispose() alone
        secondaryLayerSource = null;
        if (frame != null) {
            if (javax.swing.SwingUtilities.isEventDispatchThread()) frame.dispose();
            else javax.swing.SwingUtilities.invokeLater(frame::dispose);
        }
    }

    /**
     * Retrieves the current scene as an image.
     *
     * @return the bitmap image of the current scene, or {@code null} if the viewer is not initialized
     */
    @Override
    public ImagePlus snapshot() {
        return ImpUtils.fromComponent("BDV Snapshot", getViewerCanvas());
    }

    @Override
    public ViewerFrame getViewerFrame() {
        if (bdvHandle == null) return null;
        final java.awt.Container top = bdvHandle.getSplitPanel().getTopLevelAncestor();
        return (top instanceof ViewerFrame f) ? f : null;
    }

    @Override
    protected JSplitPane getViewerSplitPanel() {
        return (bdvHandle == null) ? null : bdvHandle.getSplitPanel();
    }

    @Override
    public int getViewerWidth() {
        return (viewerPanel == null) ? 0 : viewerPanel.getDisplay().getWidth();
    }

    @Override
    public int getViewerHeight() {
        return (viewerPanel == null) ? 0 : viewerPanel.getDisplay().getHeight();
    }

    @Override
    public Component getViewerCanvas() {
        return (viewerPanel == null) ? null : viewerPanel.getDisplay();
    }

    @Override
    public AffineTransform3D getViewerTransform() {
        final AffineTransform3D t = new AffineTransform3D();
        if (viewerPanel != null) viewerPanel.state().getViewerTransform(t);
        return t;
    }

    @Override
    public void setViewerTransform(final AffineTransform3D target, final long durationMs) {
        if (viewerPanel == null) return;
        final AffineTransform3D current = getViewerTransform();
        viewerPanel.setTransformAnimator(
                new SimilarityTransformAnimator(current, target, 0, 0, durationMs));
        // A click landing while this animation is still interpolating would resolve against a stale
        // transform (see AbstractTracer#handleClick's settle check and Bvv#setViewerTransform's twin of
        // this), e.g. flyTo(), BookmarkManager, SeedManager, or GuidedTutorial#rotate().
        if (tracer != null && durationMs > 0) {
            tracer.tracingSettleUntilMs = System.currentTimeMillis() + durationMs + TRANSFORM_SETTLE_BUFFER_MS;
        }
    }

    @Override
    protected bdv.viewer.SynchronizedViewerState getViewerState() {
        return (viewerPanel == null) ? null : viewerPanel.state();
    }

    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    protected void addSceneSource(final bdv.viewer.Source<?> source, final double min, final double max) {
        if (bdvHandle == null) throw new IllegalStateException("The viewer is not open");
        final BdvStackSource<?> added = BdvFunctions.show((bdv.viewer.Source) source, 1,
                BdvOptions.options().addTo(bdvHandle));
        added.setDisplayRange(min, max);
    }

    @Override
    protected bdv.viewer.ConverterSetups getConverterSetups() {
        return (bdvHandle == null) ? null : bdvHandle.getConverterSetups();
    }

    @Override
    protected String getSettingsTag() {
        return "bdv";
    }

    @Override
    protected void loadViewerSettings(final String path) throws Exception {
        logSetupState("BDV-SETTINGS before load of " + path);
        java.io.File remapped = null;
        try {
            remapped = ViewerSettingsUtils.remapIds(new java.io.File(path), setupIdToName());
            bigDataViewer().loadSettings(remapped.getAbsolutePath());
        } finally {
            if (remapped != null && !remapped.getPath().equals(path)) remapped.delete();
            logSetupState("BDV-SETTINGS after load");
        }
    }

    @Override
    protected void saveViewerSettings(final String path) throws Exception {
        logSetupState("BDV-SETTINGS before save to " + path);
        bigDataViewer().saveSettings(path);
        ViewerSettingsUtils.tagSourceNames(new java.io.File(path), setupIdToName());
    }

    /** Logs SetupAssignments (BDV settings) vs live ConverterSetups ids and groups */
    private void logSetupState(final String header) {
        try {
            final var sa = bigDataViewer().getSetupAssignments();
            final var groups = sa.getMinMaxGroups();
            final var sb = new StringBuilder(header).append('\n');
            sb.append("  SetupAssignments: ").append(sa.getConverterSetups().size())
                    .append(" setups, ").append(groups.size()).append(" groups\n");
            for (final var cs : sa.getConverterSetups()) {
                sb.append("    id=").append(cs.getSetupId()).append(" groupIdx=")
                        .append(groups.indexOf(sa.getMinMaxGroup(cs))).append('\n');
            }
            final var live = bdvHandle.getViewerPanel().state().getSources();
            sb.append("  Live sources: ").append(live.size()).append('\n');
            for (final var soc : live) {
                final var cs = bdvHandle.getConverterSetups().getConverterSetup(soc);
                sb.append("    ").append(soc.getSpimSource().getName()).append(" id=")
                        .append(cs == null ? "null" : cs.getSetupId())
                        .append(" inSetupAssignments=")
                        .append(cs != null && sa.getConverterSetups().contains(cs)).append('\n');
            }
            SNTUtils.log(sb.toString());
        } catch (final Exception ex) {
            SNTUtils.log("BDV-SETTINGS logging failed: " + ex);
        }
    }

    private bdv.BigDataViewer bigDataViewer() {
        if (bdvHandle instanceof bdv.util.BdvHandleFrame hf) return hf.getBigDataViewer();
        throw new UnsupportedOperationException("Settings are only supported for BDV windows");
    }

    @Override
    protected void showShortcuts(final GuiUtils gui) {
        final ViewerFrame vf = getViewerFrame();
        gui.showKeyboardShortcuts(
                new InputMap[] {
                        vf.getKeybindings().getConcatenatedInputMap(),
                        viewerPanel.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
                },
                vf.getKeybindings().getConcatenatedActionMap(),
                viewerPanel.getActionMap() // picks up snt-add-marker
        );
    }

    @Override
    protected void awaitRender(final Runnable trigger, final long settleMillis) throws InterruptedException {
        final java.util.concurrent.atomic.AtomicLong lastRender = new java.util.concurrent.atomic.AtomicLong(-1);
        final bdv.viewer.TransformListener<AffineTransform3D> listener = t -> lastRender.set(System.nanoTime());
        // Listener goes in first so that a fast render cannot be missed
        viewerPanel.renderTransformListeners().add(listener);
        try {
            trigger.run();
            // The viewer renders progressively (coarse screen scales and lower res. levels first), notifying at each
            // pass. Wait for the 1st render, then until no new render has arrived for settleMillis (finest pass drawn)
            final long quietNanos = settleMillis * 1_000_000L;
            final long deadline = System.nanoTime() + 5_000_000_000L;
            while (System.nanoTime() < deadline) {
                final long last = lastRender.get();
                if (last > 0 && System.nanoTime() - last > quietNanos) break;
                Thread.sleep(25);
            }
            Thread.sleep(50); // brief pause for the canvas paint to finish
        } finally {
            viewerPanel.renderTransformListeners().remove(listener);
        }
    }

    @Override
    public void showViewerMessage(final String msg) {
        if (viewerPanel != null) viewerPanel.showMessage(msg);
    }

    @Override
    protected org.scijava.ui.behaviour.util.InputActionBindings getKeybindings() {
        final ViewerFrame vf = getViewerFrame();
        return (vf == null) ? null : vf.getKeybindings();
    }

    @Override
    public void getGlobalMouseCoordinates(final RealPoint pos) {
        if (viewerPanel != null) viewerPanel.getGlobalMouseCoordinates(pos);
    }

    @Override
    protected SourceAndConverter<?> getCurrentSource() {
        return (viewerPanel == null) ? null : viewerPanel.state().getCurrentSource();
    }

    @Override
    protected Action getViewerAction(final String name) {
        if (bdvHandle.getSplitPanel().getTopLevelAncestor() instanceof bdv.viewer.ViewerFrame vf)
            return vf.getKeybindings().getConcatenatedActionMap().get(name);
        return null;
    }

    @Override
    public void addMouseListenerToDisplay(final java.awt.event.MouseListener ml) {
        if (viewerPanel != null) viewerPanel.getDisplay().addMouseListener(ml);
    }

    @Override
    public void resetView() {
        if (viewerPanel == null) return;
        InitializeViewerState.initTransform(
                viewerPanel.getDisplay().getWidth(),
                viewerPanel.getDisplay().getHeight(),
                false, viewerPanel.state());
        viewerPanel.requestRepaint();
    }

    @Override
    public boolean isOpen() {
        final JFrame f = getViewerFrame();
        return f != null && f.isDisplayable();
    }

    @Override
    public void repaint() {
        if (viewerPanel != null) viewerPanel.requestRepaint();
    }

    /**
     * @see AbstractBigViewer#resyncCalibrationFromActiveSource()
     */
    @Override
    public void resyncCalibrationFromActiveSource() {
        if (tracer != null) tracer.forceSyncFromActiveSource();
    }

    /**
     * Lightweight alternative to {@link #syncPathManagerList()} for pure selection changes: patches
     * color/thickness in place for already-rendered trees. Mirrors {@link Bvv#updateSelection()}
     *
     * @throws IllegalArgumentException if this viewer is not tethered to a SNT instance
     */
    public void updateSelection() {
        if (snt == null)
            throw new IllegalArgumentException("This function is only available in snt-aware Bdv instances");
        if (pathOverlay != null) pathOverlay.recolor();
        refreshEditNodesOnSelectionChange();
    }

    @Override
    public void syncOverlays() {
        if (pathOverlay != null) pathOverlay.updatePaths();
        if (annotationOverlay != null) annotationOverlay.updateScene();
    }

    @Override
    public Bvv.AnnotationOverlay annotations() {
        // No live viewer yet (e.g. called before show()): overlay creation needs a
        // real viewerPanel, so defer rather than NPE-ing inside initializeOverlays()
        if (viewerPanel == null) return null;
        if (annotationOverlay == null) initializeOverlays();
        return annotationOverlay;
    }

    @Override
    public float getDefaultMarkerSize() {
        return 5f;
    }

    @Override
    public Color getDefaultMarkerColor() {
        return null; // let BookmarkManager use its own color cycle
    }

    @Override
    public int getCurrentTimepoint() {
        return (viewerPanel == null) ? 1 : viewerPanel.state().getCurrentTimepoint() + 1;
    }

    @Override
    public void setCurrentTimepoint(final int timepoint) {
        if (viewerPanel != null) viewerPanel.state().setCurrentTimepoint(Math.max(0, timepoint - 1));
    }

    @Override
    protected BookmarkManager createMarkerManager() {
        return new BookmarkManager(this);
    }

    /**
     * Returns the underlying {@link BdvHandle} that manages sources and the viewer state.
     */
    public BdvHandle getBdvHandle() {
        return bdvHandle;
    }

    /**
     * Returns the BDV display panel.
     * Unlike BVV, BDV uses a {@link ViewerPanel} (orthographic slice viewer).
     */
    public ViewerPanel getViewerPanel() {
        return viewerPanel;
    }

    @Override
    protected void applyAutoBrightness(final BrightnessScope scope) {
        if (bdvHandle == null || viewerPanel == null) return;
        ViewerSettingsUtils.applyBrightnessScope(scope, viewerPanel.state(), bdvHandle.getConverterSetups(), getCurrentSource(), "BDV");
    }

    /**
     * Returns the rendering options controlling path thickness, transparency, etc.
     * For BDV, slab clipping options have no effect (slab mode is BVV-only).
     */
    @Override
    public PathRenderingOptions getRenderingOptions() {
        return renderingOptions;
    }

    @Override
    public PathRenderingOptions.Style getDefaultRenderingStyle() {
        return PathRenderingOptions.Style.FRUSTA;
    }

    /**
     * Shifts all rendered trees by (offsetX, offsetY, offsetZ) in world coordinates, for rendering
     * purposes only.*/
    @Override
    public void setPathOverlayOffset(final double offsetX, final double offsetY, final double offsetZ) {
        renderingOptions.pathOffset = (offsetX == 0 && offsetY == 0 && offsetZ == 0)
                ? null : SNTPoint.of(offsetX, offsetY, offsetZ);
        // Offset is read fresh from renderingOptions on every computeScreenData() call, but the screen-data
        // cache is keyed off a structural fingerprint that doesn't change here; force a full recompute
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
     * Switches between frustum (radius-based) and centerline rendering.
     * Invalidates the overlay cache and requests a repaint.
     */
    @Override
    public void setDisplayRadii(final boolean display) {
        renderingOptions.setDisplayRadii(display);
        if (pathOverlay != null) pathOverlay.overlayRenderer.invalidateCache();
        syncOverlays();
    }

    /** Returns whether paths are rendered as frusta (true) or centerlines (false). */
    public boolean getDisplayRadii() {
        return renderingOptions.isDisplayRadii();
    }


    /**
     * Initializes path and annotation overlays using the shared BVV renderer classes.
     * dCam is set to Double.MAX_VALUE so the perspective formula dCam/(dCam+z) = 1.0
     * exactly (IEEE 754: MAX_VALUE + finite = MAX_VALUE), giving orthographic rendering.
     */
    private void initializeOverlays() {
        final BigViewerPanel bvp = adapt(viewerPanel);

        if (pathOverlay != null) pathOverlay.dispose();
        pathOverlay = new Bvv.PathOverlay(bvp, this, renderingOptions);
        pathOverlay.overlayRenderer.dCam = Double.MAX_VALUE; // orthographic projection

        if (annotationOverlay != null) annotationOverlay.dispose();
        annotationOverlay = new Bvv.AnnotationOverlay(bvp, renderingOptions);
        // dCam=MAX_VALUE => orthographic (same formula as pathOverlay); near/far set by updateSliceClip
        annotationOverlay.setCamParams(Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE);
        // Flush any markers added while annotations() was returning null (viewer not live yet)
        if (hasMarkerManager()) getMarkerManager().resyncOverlay();

        // Slice-aware clipping: paths and annotations outside +-0.5 voxels are hidden.
        renderingOptions.setClipPathsToSlab(true);
        renderingOptions.setClipAnnotationsToSlab(true);

        // Seed clip values from the current transform, then keep them live.
        final AffineTransform3D initialTransform = new AffineTransform3D();
        viewerPanel.state().getViewerTransform(initialTransform);
        updateSliceClip(initialTransform);

        if (!sliceClipListenerRegistered) {
            sliceClipListenerRegistered = true;
            viewerPanel.transformListeners().add(this::updateSliceClip);
            // Release resources when the window goes away. NB: SNTUI replaces the frame's window listeners when
            // tethered to this viewer, and calls dispose() itself
            final ViewerFrame frame = getViewerFrame();
            if (frame != null) {
                frame.addWindowListener(new java.awt.event.WindowAdapter() {
                    @Override
                    public void windowClosed(final java.awt.event.WindowEvent e) {
                        dispose();
                    }
                });
            }
        }

        // Only ever constructed once per viewer instance: initializeOverlays() only runs the first
        // time a source is shown in a fresh window (guarded by bdvHandle == null at each call site),
        // so this can't leave a stale Tracer's mouse listener attached alongside a new one
        if (snt != null && tracer == null) {
            tracer = new Tracer(snt);
            registerActiveSourceListener(viewerPanel.state());
            installContextMenu();
            if (snt.getUI() != null) snt.getUI().setBdv(this); // setBdv again, now that its window is available
        }

        initializeCardPanel();
    }

    /** Returns the base BdvOptions: either a fresh instance or addTo existing handle. */
    private BdvOptions baseOpts() {
        final BdvOptions opts = (bdvHandle == null) ? BdvOptions.options() : BdvOptions.options().addTo(bdvHandle);
        return opts.frameTitle("SNT BDV");
    }

    /**
     * Builds a diagonal AffineTransform3D from the current {@link #cal} values.
     * Used to bake voxel calibration into a CalibratedSource or BdvOptions.sourceTransform.
     */
    private AffineTransform3D calToTransform() {
        final AffineTransform3D t = new AffineTransform3D();
        if (cal != null) {
            t.set(cal[0], 0, 0);
            t.set(cal[1], 1, 1);
            t.set(cal[2], 2, 2);
        }
        return t;
    }

    /**
     * Wraps {@code rai} in a {@link sc.fiji.snt.util.BigDataUtils.CalibratedSource} so that
     * the BDV scale bar reads the correct physical unit (not "pixel"). The calibration
     * is taken from the current {@link #cal} and {@link #calUnit} fields.
     * <p>
     * When {@code numTimepoints > 1}, {@code rai}'s last dimension is treated as the time
     * axis (matching how {@link sc.fiji.snt.util.ImpUtils#toImgPlus} and
     * {@code ImageJFunctions.wrap} order a single-channel hyperstack: {@code [X, Y, (Z), T]}),
     * so BDV correctly exposes a time-slider and slices per-timepoint instead of showing
     * every frame baked into one static volume. See {@code showCalibratedSource(..., numTimepoints, ...)}
     * </p>
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private BdvStackSource<?> showCalibratedBdvSource(
            final RandomAccessibleInterval<?> rai,
            final String name,
            final BdvOptions opts,
            final int numTimepoints) {
        final boolean hasTime = numTimepoints > 1;
        // BDV's renderer always calls realMax(2), so it needs at least 3 *spatial* dimensions
        // (time doesn't count). A 2D timelapse (e.g. [X, Y, T]) already has numDimensions() == 3,
        // so a naive "pad if < 3 total dims" check would never fire for it, and the singleton Z
        // it actually needs would be missing once CalibratedSource hyperSlices T away at render
        // time, leaving a bare 2D [X, Y] source that breaks BDV's realMax(2) assumption
        final int spatialDims = hasTime ? rai.numDimensions() - 1 : rai.numDimensions();
        RandomAccessibleInterval<?> rai3d = rai;
        if (spatialDims < 3) {
            final int timeAxisBeforePad = rai.numDimensions() - 1; // only meaningful when hasTime
            rai3d = Views.addDimension(rai3d, 0, 0); // always appends the new Z axis at the end
            if (hasTime) {
                // Time must stay the last axis (see timeDim below): swap the newly appended Z
                // into the slot time used to occupy, moving time back to the new last position
                rai3d = Views.permute(rai3d, timeAxisBeforePad, rai3d.numDimensions() - 1);
            }
        }
        final int timeDim = hasTime ? rai3d.numDimensions() - 1 : -1;
        final BigDataUtils.CalibratedSource src =
                new BigDataUtils.CalibratedSource(
                        rai3d, (NumericType) rai3d.getType(), calToTransform(), name,
                        cal != null ? cal : new double[]{1, 1, 1},
                        calUnit != null ? calUnit : "pixel", timeDim);
        return BdvFunctions.show(src, Math.max(1, numTimepoints), opts);
    }

    /**
     * Updates the overlay slice-clip bounds whenever the viewer transform changes.
     * In BDV, viewerCoords[2] = depth of a world point from the current viewing plane.
     * We allow paths within +-halfZ viewer units, where halfZ is half the voxel extent
     * projected onto the viewing direction. This accounts for oblique views: all three
     * world axes contribute to viewer-Z when the view is rotated.
     */
    private void updateSliceClip(final AffineTransform3D transform) {
        if (pathOverlay == null) return;
        final double cX = (cal != null && cal.length > 0) ? cal[0] : 1.0;
        final double cY = (cal != null && cal.length > 1) ? cal[1] : 1.0;
        final double cZ = (cal != null && cal.length > 2) ? cal[2] : 1.0;
        // Half-voxel extent along the viewing direction (Z row of the viewer transform)
        final double halfZ = 0.5 * (Math.abs(transform.get(2, 0)) * cX
                + Math.abs(transform.get(2, 1)) * cY
                + Math.abs(transform.get(2, 2)) * cZ);
        // Floor of 0.5 prevents all paths disappearing at degenerate transforms
        final double slabZ = Math.max(halfZ, 0.5);
        pathOverlay.overlayRenderer.nearClip = slabZ;
        pathOverlay.overlayRenderer.farClip  = slabZ;
        pathOverlay.overlayRenderer.invalidateCache();
        if (annotationOverlay != null)
            annotationOverlay.setCamParams(Double.MAX_VALUE, slabZ, slabZ);
    }

    /** Places a marker at the current mouse position (M key) */
    private Action addMarkerAction() {
        return new AbstractAction("Add Marker") {
            @Override
            public void actionPerformed(final java.awt.event.ActionEvent e) {
                final RealPoint pos = new RealPoint(3);
                getGlobalMouseCoordinates(pos);
                placeMarker(pos.positionAsDoubleArray());
            }
        };
    }

    private void initializeCardPanel() {
        // addCard() below builds JComponents (Card/HeaderPanel) directly, which is
        // unsafe if this runs off-EDT (e.g. from a SciJava command thread): it can
        // deadlock against a concurrent EDT repaint of the same CardPanel (BDV's
        // internal card lock vs the AWT tree lock, acquired in opposite order)
        if (!SwingUtilities.isEventDispatchThread()) {
            try {
                SwingUtilities.invokeAndWait(this::initializeCardPanel);
            } catch (final Exception e) {
                SNTUtils.log("BDV: failed to initialize card panel on EDT (" + e.getMessage() + ")");
            }
            return;
        }
        bdvHandle.getSplitPanel().setCollapsed(false);
        final BdvActions actions = new BdvActions();
        final bdv.ui.CardPanel cp = bdvHandle.getCardPanel();
        JComponent sceneControls = null;
        JComponent sntControls = null;
        if (cp != null) {
            cp.addCard("Scene Controls", sceneControls = sceneControlsCard = buildSceneControlToolbar(), true);
            cp.addCard("SNT Controls", sntControls = sntControlsCard = sntAnnotationsCard(actions), true);
            addResolutionLevelsCard(cp, actions);
            installFileDrop(cp);
            collapseGroupsCard(cp);
            SwingUtilities.invokeLater(() -> {
                cp.setCardExpanded("Scene Controls", true);
                cp.setCardExpanded("SNT Controls", true);
            });
            resizeCardPanelsAsNeeded(cp.getComponent()); // in case the Unmixing channel card was not added
            initProgressBar(cp);
        }

        // M and H keys via BDV's keybindings system so the trigger layer sees them
        if (bdvHandle.getSplitPanel().getTopLevelAncestor() instanceof bdv.viewer.ViewerFrame vf) {
            final javax.swing.InputMap sntIMap = new javax.swing.InputMap();
            final javax.swing.ActionMap sntAMap = new javax.swing.ActionMap();
            registerSntKeybindings(sntIMap, sntAMap, actions, addMarkerAction(), tracer);
            registerKeyframeCapture(sntIMap, sntAMap);
            // Command palette shortcut: wired unconditionally (not just in Stream mode), since the BDV
            // window can be opened in classic mode too, and its own keybindings layer needs this regardless
            if (snt != null && snt.getUI() != null) {
                registerCommandFinderAccelerator(sntIMap, sntAMap, snt.getUI().getCommandFinder());
            }
            vf.getKeybindings().addInputMap("snt", sntIMap);
            vf.getKeybindings().addActionMap("snt", sntAMap);
            // Surface BDV's own native commands in the command palette. Stream mode only: in classic
            // mode the palette already reaches this viewer through SNTUI's regular scraped menus/toolbars
            if (snt != null && snt.isStreamMode() && snt.getUI() != null) {
                registerNativeCommands(snt.getUI().getCommandFinder(),
                        vf.getKeybindings().getConcatenatedActionMap(),
                        vf.getKeybindings().getConcatenatedInputMap(),
                        List.of("SNT Stream (BDV)"),
                        new FlatSVGIcon("gui/bdv-logo-dark.svg", IconFactory.defaultSize(), IconFactory.defaultSize()),
                        NATIVE_NAMES_EXCLUDED_FROM_PALETTE,
                        NATIVE_KEYS_EXCLUDED_FROM_PALETTE);

                // Add callouts for the on-boarding tour
                if (sceneControls != null) {
                    CalloutManager.add(sceneControls, CalloutManager.AUTO,
                            "This toolbar allows for quick scene adjustments.", CalloutManager.groupFor(snt), CalloutManager.size() + 1);
                }
                if (sntControls != null) {
                    CalloutManager.add(sntControls, CalloutManager.AUTO,
                            "This toolbar controls tracing operations<br>and rendering of annotations.", CalloutManager.groupFor(snt), CalloutManager.size() + 1);
                }
            }
        }
    }

    private JComponent sntAnnotationsCard(final BdvActions actions) {
        final JToolBar bar = createToolbar(); // shared with Bvv's own SNT Annotations toolbar
        bar.setFloatable(false);

        // group 1: tracing controls (none/auto/manual). Unlike Bvv, there is no "Center on Click" strategy to expose
        // here (see Tracer#resolveClickWorldPosition), so there is nothing to recenter
        if (tracer != null) {
            final ButtonGroup bg1 = new ButtonGroup();
            final JToggleButton b0 = GuiUtils.Buttons.toolbarToggleButton(tracer.getDisableTracingAction(),
                    "No tracing", IconFactory.GLYPH.HAND, IconFactory.GLYPH.HAND);
            final JToggleButton b1 = GuiUtils.Buttons.toolbarToggleButton(tracer.getToggleAction(true),
                    "Start manual tracing", IconFactory.GLYPH.PEN, IconFactory.GLYPH.PEN);
            final JToggleButton b2 = GuiUtils.Buttons.toolbarToggleButton(tracer.getToggleAction(false),
                    "Start interactive tracing", IconFactory.GLYPH.ROUTE, IconFactory.GLYPH.ROUTE);
            bg1.add(b0);
            bg1.add(b1);
            bg1.add(b2);
            // Non-focusable: Space is also the native Swing "activate the focused button" key, so a toggle button left
            // focused after being clicked would double-fire alongside the hold-to-toggle-tracing Space binding above
            // (see getToggleTracingHoldPressAction/ReleaseAction) instead of leaving Space to that binding alone.
            b0.setFocusable(false);
            b1.setFocusable(false);
            b2.setFocusable(false);
            b0.setSelected(true); // matches tracingEnabled's initial false
            tracer.installTracingModeButtons(b0, b1, b2);
            bar.add(b0);
            bar.add(b1);
            bar.add(b2);
            bar.addSeparator();
            bar.add(Box.createHorizontalGlue());
            bar.addSeparator();
        }

        // group 2: annotations/paths
        final JToggleButton toggleAroundCursor = GuiUtils.Buttons.toolbarToggleButton(actions.togglePersistentAnnotationsAction(),
                "Restrict display of annotations around cursor",
                IconFactory.GLYPH.COMPUTER_MOUSE, IconFactory.GLYPH.COMPUTER_MOUSE);
        final JToggleButton offsetActivate = GuiUtils.Buttons.toolbarToggleButton(actions.setCanvasOffsetAction(),
                "Change annotations offset",
                IconFactory.GLYPH.MOVE, IconFactory.GLYPH.MOVE);
        offsetActivate.setDisabledIcon(IconFactory.buttonIcon(IconFactory.GLYPH.MOVE, GuiUtils.Colors.disabledComponentColor(), 1f));

        final JCheckBoxMenuItem toggleVisibility = new JCheckBoxMenuItem(actions.toggleVisibilityAction(toggleAroundCursor, offsetActivate));
        toggleVisibility.setToolTipText("<html>Show/hide annotations.<br>Hold H to temporarily hide annotations.");
        toggleVisibility.setToolTipText("Show/Hide All Annotations");
        IconFactory.assignDoubleIcon(toggleVisibility, IconFactory.GLYPH.EYE, IconFactory.GLYPH.EYE_SLASH, IconFactory.GLYPH.CHECK_DOUBLE);
        bar.add(actions.visibilityOptionsButton(toggleVisibility));
        bar.add(toggleAroundCursor);
        bar.add(offsetActivate);

        bar.addSeparator();
        bar.add(Box.createHorizontalGlue());
        bar.addSeparator();
        bar.add(GuiUtils.Buttons.toolbarButton(actions.pathRenderingOptionsAction(),
                "Set rendering options of annotations"));
        bar.addSeparator();
        bar.add(Box.createHorizontalGlue());
        bar.addSeparator();

        // Only shown for a true standalone viewer (no SNT/SNTUI at all). Whenever an SNTUI is present,
        // showMarkerManagerAction() redirects to the Bookmarks tab instead of opening this viewer's own floating dialog
        if (getSNT() == null || getSNT().getUI() == null) {
            final JToggleButton markerButton = GuiUtils.Buttons.toolbarToggleButton(
                    actions.showMarkerManagerAction(),
                    "<html>Show/hide the Markers table.<br>"
                            + "Press M in the viewer to place a marker at the cursor position.",
                    IconFactory.GLYPH.MARKER, IconFactory.GLYPH.MARKER);
            // Sync button state with panel visibility
            getMarkerManager().getViewerDialogPanel().addComponentListener(new java.awt.event.ComponentAdapter() {
                @Override
                public void componentShown(final java.awt.event.ComponentEvent e) {
                    markerButton.setSelected(true);
                }
                @Override
                public void componentHidden(final java.awt.event.ComponentEvent e) {
                    markerButton.setSelected(false);
                }
            });
            bar.add(markerButton);

            bar.addSeparator();
            bar.add(Box.createHorizontalGlue());
            bar.addSeparator();
        }

        // sync/options
        if (snt != null) {
            bar.add(GuiUtils.Buttons.toolbarButton(actions.syncPathManagerAction(), "Sync Path Manager changes"));
        } else {
            bar.add(optionsButton(actions));
        }

        if (tracer != null) {
            final JPanel panel = new JPanel(new BorderLayout());
            panel.add(bar, BorderLayout.NORTH);
            // tracingStatusRow()/optionsButton(): inherited from AbstractBigViewer (shared with Bvv)
            panel.add(tracingStatusRow(actions, tracer), BorderLayout.SOUTH);
            return panel;
        }
        return bar;
    }

    private JToolBar buildSceneControlToolbar() {
        final JPopupMenu menu = new JPopupMenu();
        addSharedSceneOptions(menu, new Actions());
        return finishSceneControlToolbar(buildBaseSceneControlToolbar(), menu);
    }

    private class BdvActions extends Actions {

        Action pathRenderingOptionsAction() {
            return new AbstractAction("Path Rendering Options", IconFactory.buttonIcon(IconFactory.GLYPH.SLIDERS, 1f)) {
                @Override
                public void actionPerformed(final java.awt.event.ActionEvent e) {
                    final HashMap<String, Object> inputs = new HashMap<>();
                    inputs.put("bdv", Bdv.this);
                    SNTUtils.getContext().getService(CommandService.class).run(BdvRenderingOptionsCmd.class, true, inputs);
                }
            };
        }

    }

    /**
     * BDV's tracing state machine: supplies its two genuinely viewer-specific bits (direct click-to-world resolution;
     * no active channel/frame recentering) without any ray-casting. BDV's slice cursor already sits exactly on the
     * clicked position, so {@link #getGlobalMouseCoordinates(RealPoint)} is all that's needed. Wired to BDV's own
     * toolbar (see {@link #sntAnnotationsCard(BdvActions)}), status row, and
     * Enter/Esc/Z keybindings (see {@link #initializeCardPanel()}), mirroring  Bvv's counterpart
     */
    private class Tracer extends AbstractTracer {

        Tracer(final SNT snt) {
            super(snt);
        }

        /**
         * Direct coordinate read: BDV is an orthographic 2D slice viewer, so the cursor's world position
         * is unambiguous at the current slice depth and no ray-casting/peak-search is needed
         */
        @Override
        protected double[] resolveClickWorldPosition(final MouseEvent e) {
            final RealPoint pos = new RealPoint(3);
            getGlobalMouseCoordinates(pos);
            return pos.positionAsDoubleArray();
        }

        @Override
        protected Bvv.PathOverlay ensurePathOverlay() {
            if (pathOverlay == null)
                SNTUtils.log("BDV: Tracer#ensurePathOverlay() called before an image was shown; pathOverlay is not yet initialized");
            return pathOverlay;
        }

        /**
         * NB: BDV does not (yet) have a dedicated click-highlight overlay of its own, so this reuses
         * the viewer's shared {@link #annotationOverlay} (also used for bookmarks/markers). Acceptable
         * for now since click highlights are transient and infrequent; a future pass could give BDV its
         * own dedicated overlay instance, mirroring  Bvv's counterpart
         */
        @Override
        protected Bvv.AnnotationOverlay ensureTracingOverlay() {
            if (annotationOverlay == null)
                SNTUtils.log("BDV: Tracer#ensureTracingOverlay() called before an image was shown; annotationOverlay is not yet initialized");
            return annotationOverlay;
        }

        @Override
        protected void clearTracingOverlayContents() {
            if (annotationOverlay != null) annotationOverlay.clear();
        }

        @Override
        protected void disposeTracingOverlay() {
            // no-op: the shared annotationOverlay is owned/disposed by Bdv itself (see #initializeOverlays()),
        }

        /** Mirrors Bvv's counterpart, adapted to BDV's own {@link ViewerPanel}. */
        @Override
        protected void syncChannelFromActiveSource() {
            if (snt == null || viewerPanel == null) return;
            try {
                final SourceAndConverter<?> current = viewerPanel.state().getCurrentSource();
                if (current == null) return;
                final int timepoint = viewerPanel.state().getCurrentTimepoint();
                final var spimSource = current.getSpimSource();
                final var rai = spimSource.getSource(timepoint, 0); // level 0: full resolution
                final var vd = spimSource.getVoxelDimensions();
                snt.setImageMetadata((int) rai.dimension(0), (int) rai.dimension(1),
                        rai.numDimensions() > 2 ? (int) rai.dimension(2) : 1,
                        (vd == null) ? 0 : vd.dimension(0), (vd == null) ? 0 : vd.dimension(1),
                        (vd == null) ? 0 : vd.dimension(2), (vd == null) ? null : vd.unit());
                snt.setImageData(rai);
                final int channelIdx = viewerPanel.state().getSources().indexOf(current); // 0-based, or -1 if not found
                snt.setChannelAndFrame(channelIdx + 1, timepoint + 1); // setChannelAndFrame coerces <=0 to 1
            } catch (final Exception ex) {
                SNTUtils.log("BDV: could not sync tracing channel from active source (" + ex.getMessage() + ")");
            }
        }

        /** Mirrors  Bvv's counterpart adapted to BDV's own {@link ViewerPanel}. */
        @Override
        protected int[] peekActiveChannelFrame() {
            if (viewerPanel == null) return null;
            try {
                final SourceAndConverter<?> current = viewerPanel.state().getCurrentSource();
                if (current == null) return null;
                final int timepoint = viewerPanel.state().getCurrentTimepoint();
                final int channelIdx = viewerPanel.state().getSources().indexOf(current); // 0-based, or -1 if not found
                return new int[]{Math.max(1, channelIdx + 1), Math.max(1, timepoint + 1)};
            } catch (final Exception ex) {
                return null;
            }
        }

        /** Mirrors  Bvv's counterpart */
        @Override
        protected void setTracingStatus(final boolean busy, final String message) {
            if (tracingStatusBar == null) return; // toolbar not built yet
            SwingUtilities.invokeLater(() -> {
                tracingStatusBar.setIndeterminate(busy);
                tracingStatusBar.setString(busy && message != null ? message : "");
                if (tracingCancelButton != null) tracingCancelButton.setEnabled(busy);
            });
        }

        /** Disables the status row/Cancel button while manually tracing (nothing to cancel/report). */
        @Override
        protected void onManualTraceModeChanged(final boolean manualTraceFlag) {
            if (tracingStatusBar != null && tracingCancelButton != null) {
                tracingStatusBar.setEnabled(!manualTraceFlag);
                tracingCancelButton.setEnabled(!manualTraceFlag);
            }
        }

        /** Keeps {@link Bdv#tracingUndoButton} in sync with whether there is anything to undo. */
        @Override
        protected void updateUndoButtonState(final boolean hasUndo) {
            if (tracingUndoButton != null) tracingUndoButton.setEnabled(hasUndo);
        }
    }

    /**
     * Adapts a BDV {@code ViewerPanel} to the {@link BigViewerPanel} interface
     * so that {@link Bvv.OverlayRenderer} and {@link Bvv.AnnotationOverlay.AnnRenderer}
     * can be shared between BDV and BVV.
     */
    static BigViewerPanel adapt(final ViewerPanel p) {
        return new BigViewerPanel() {
            @Override public int getDisplayWidth()  { return p.getDisplay().getWidth();  }
            @Override public int getDisplayHeight() { return p.getDisplay().getHeight(); }
            @Override public void addOverlay(final bdv.viewer.OverlayRenderer r)    { p.getDisplay().overlays().add(r); }
            @Override public void removeOverlay(final bdv.viewer.OverlayRenderer r) { p.getDisplay().overlays().remove(r); }
            @Override public void getViewerTransform(final AffineTransform3D t) { p.state().getViewerTransform(t); }
            @Override public void getGlobalMouseCoordinates(final RealPoint pos) { p.getGlobalMouseCoordinates(pos); }
            @Override public void requestRepaint() { p.requestRepaint(); }
            @Override public int getCurrentTimepoint() { return p.state().getCurrentTimepoint(); }
        };
    }
}
