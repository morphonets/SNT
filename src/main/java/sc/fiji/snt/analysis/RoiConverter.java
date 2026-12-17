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

package sc.fiji.snt.analysis;

import java.awt.Color;
import java.awt.Rectangle;
import java.awt.geom.AffineTransform;
import java.awt.geom.Rectangle2D;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import ij.ImagePlus;
import ij.gui.Arrow;
import ij.gui.ImageRoi;
import ij.gui.Line;
import ij.gui.OvalRoi;
import ij.gui.Overlay;
import ij.gui.PointRoi;
import ij.gui.PolygonRoi;
import ij.gui.Roi;
import ij.gui.ShapeRoi;
import ij.gui.TextRoi;
import ij.io.RoiDecoder;
import ij.io.RoiEncoder;
import ij.measure.Measurements;
import ij.plugin.RoiEnlarger;
import ij.plugin.frame.RoiManager;
import ij.process.FloatPolygon;
import ij.process.ImageProcessor;
import ij.process.ImageStatistics;
import sc.fiji.snt.Path;
import sc.fiji.snt.plugin.ROIExporterCmd;
import sc.fiji.snt.SNTUtils;
import sc.fiji.snt.Tree;
import sc.fiji.snt.hyperpanes.MultiDThreePanes;
import sc.fiji.snt.analysis.detection.Detection;
import sc.fiji.snt.util.BoundingBox;
import sc.fiji.snt.util.BigDataUtils;
import sc.fiji.snt.util.PointInCanvas;
import sc.fiji.snt.util.IOUtils;
import sc.fiji.snt.util.ImpUtils;
import sc.fiji.snt.util.PointInImage;

/**
 * Converts SNT {@link Path}s into (IJ1) ROIs.
 *
 * @see ROIExporterCmd
 * @author Tiago Ferreira
 */
public class RoiConverter {

	static { net.imagej.patcher.LegacyInjector.preinit(); } // required for _every_ class that imports ij. classes

	/** SNT's XY view (the default export plane) */
	public static final int XY_PLANE = MultiDThreePanes.XY_PLANE;
	/** SNT's ZY view */
	public static final int ZY_PLANE = MultiDThreePanes.ZY_PLANE;
	/** SNT's XZ view */
	public static final int XZ_PLANE = MultiDThreePanes.XZ_PLANE;

	private float width = -1f; // -1: use mean path diameter
	private int exportPlane = XY_PLANE;
	private boolean useSWCcolors;
	private final ImagePlus imp;
	private final boolean twoD;
	private final TreeStatistics tStats;
	// Hyperstack dimensions used solely to encode the per-point composite stack index of multi-point ROIs
	private final int nChannels;
	private final int nSlices;
	private final int nFrames;

	/**
	 * Instantiates a new Converter. Since an image has not been specified, C,Z,T
	 * positions may not be properly for converted nodes.
	 *
	 * @param tree the Tree to be converted
	 */
	public RoiConverter(final Tree tree) {
		tStats = new TreeStatistics(tree);
		imp = null;
		twoD = !tree.is3D();
		final int[] dims = estimateHyperstackDims(tree);
		nChannels = dims[0];
		nSlices = dims[1];
		nFrames = dims[2];
	}

	/**
	 * Instantiates a new Converter.
	 *
	 * @param path the Path to be converted
	 * @param imp the image associated with the Tree, used to properly assign C,T
	 *          positions of converted nodes
	 */
	public RoiConverter(final Path path, ImagePlus imp) {
		this(new Tree(Collections.singleton(path)), imp);
	}

	/**
	 * Instantiates a new Converter.
	 *
	 * @param paths the collection of Paths to be converted
	 * @param imp   the image associated with the collection, used to properly
	 *              assign C,T positions of converted nodes
	 */
	public RoiConverter(final Collection<Path> paths, final ImagePlus imp) {
		this(new Tree(paths), imp);
	}

	/**
	 * Instantiates a new Converter.
	 *
	 * @param tree the Tree to be converted
	 * @param imp the image associated with the Tree, used to properly assign C,T
	 *          positions of converted nodes
	 */
	public RoiConverter(final Tree tree, final ImagePlus imp) {
		tStats = new TreeStatistics(tree);
		this.imp = imp;
		twoD = imp.getNSlices() == 1;
		nChannels = imp.getNChannels();
		nSlices = imp.getNSlices();
		nFrames = imp.getNFrames();
	}

	/**
	 * Best-effort {channels, slices, frames} estimate for a Tree with no associated image: the max
	 * channel/frame tagged on its paths, and the Z-extent (in unscaled/pixel units) spanned by their
	 * nodes. Only used to keep per-point hyperstack positions internally consistent within the ROIs
	 * produced by this instance - there being no resident image, there is no "true" dimension to match.
	 */
	private static int[] estimateHyperstackDims(final Tree tree) {
		int maxChannel = 1;
		int maxFrame = 1;
		int maxZ = 0;
		for (final Path p : tree.list()) {
			if (p.getChannel() > maxChannel) maxChannel = p.getChannel();
			if (p.getFrame() > maxFrame) maxFrame = p.getFrame();
			for (int i = 0; i < p.size(); i++) {
				final int z = p.getZUnscaled(i);
				if (z > maxZ) maxZ = z;
			}
		}
		return new int[] { maxChannel, maxZ + 1, maxFrame };
	}

	/**
	 * Converts paths into 2D polyline ROIs.
	 *
	 * @param overlay the target overlay to hold converted paths
	 * @return a reference to the overlay holding paths
	 */
	public Overlay convertPaths(Overlay overlay) {
		if (overlay == null) overlay = new Overlay();
		return convertPaths(overlay, tStats.tree.list(), null);
	}

	/**
	 * Converts an ad-hoc collection of paths into 2D polyline ROIs.
	 *
	 * @param overlay the target overlay to hold converted paths
	 * @param paths   the collection of paths to be converted (e.g., a list of branches produced by {@link StrahlerAnalyzer}
	 * @return a reference to the overlay holding paths
	 */
	public Overlay convertPaths(Overlay overlay, final Collection<Path> paths) {
		if (overlay == null) overlay = new Overlay();
		return convertPaths(overlay, paths, null);
	}

	private Overlay convertPaths(final Overlay overlay, Collection<Path> paths, final String basename) {
		for (final Path p : paths) {
			if (p.size() > 1) {
				drawPathSegments(p, (basename==null) ? p.getName() : basename, overlay);
			}
			else { // Single Point Path
				final HashSet<PointInImage> pim = new HashSet<>();
				pim.add(p.getNode(0));
				convertPoints(pim, overlay, getColor(p), "SPP");
			}
		}
		return overlay;
	}

	/**
	 * Gets ROI representations of the specified path.
	 * <p>
	 * Converts the path to a list of PolygonRoi objects using the path's name
	 * as the ROI name. The conversion respects the current view setting.
	 * </p>
	 *
	 * @param path the path to convert
	 * @return a list of PolygonRoi objects representing the path
	 */
	public List<PolygonRoi> getROIs(final Path path) {
		return getROIs(path, path.getName());
	}

	private List<PolygonRoi> getROIs(final Path path, final String basename) {

		final List<PolygonRoi> polygons = new ArrayList<>();
		final Color color = getColor(path);
		final float stroke = (width < 0f) ? (float) path.getMeanRadius() * 2 : width;
		//if (stroke == 0f) stroke = 1f;
		FloatPolygon polygon = new FloatPolygon();
		int current_roi_slice = Integer.MIN_VALUE;
		int roi_identifier = 1;
		final int[] roi_pos = new int[] { path.getChannel(), 1, path.getFrame() };
		for (int i = 0; i < path.size(); ++i) {

			double x = Integer.MIN_VALUE;
			double y = Integer.MIN_VALUE;
			int slice_of_point = Integer.MIN_VALUE;

			switch (exportPlane) {
				case XY_PLANE:
					x = path.getXUnscaledDouble(i);
					y = path.getYUnscaledDouble(i);
					slice_of_point = path.getZUnscaled(i) + 1;
					break;
				case XZ_PLANE:
					x = path.getXUnscaledDouble(i);
					y = path.getZUnscaledDouble(i);
					slice_of_point = path.getYUnscaled(i) + 1;
					break;
				case ZY_PLANE:
					x = path.getZUnscaledDouble(i);
					y = path.getYUnscaledDouble(i);
					slice_of_point = path.getXUnscaled(i) + 1;
					break;
				default:
					throw new IllegalArgumentException("exportPlane is not valid");
			}

			if (current_roi_slice == slice_of_point || i == 0) {
				polygon.addPoint(x, y);
			}
			else {
				roi_pos[1] = current_roi_slice;
				final PolygonRoi polyline = polygonToRoi(polygon, roi_pos, basename, roi_identifier++, color, stroke);
				if (polyline != null) polygons.add(polyline);
				polygon = new FloatPolygon(); // reset ROI
				polygon.addPoint(x, y);
			}
			current_roi_slice = slice_of_point;
			roi_pos[1] = current_roi_slice;

		}

		// Create ROI from any remaining points
		final PolygonRoi polyline = polygonToRoi(polygon, roi_pos, basename, roi_identifier, color, stroke);
		if (polyline != null) polygons.add(polyline);

		return polygons;
	}

	/**
	 * Converts all the tips associated with the parsed paths into
	 * {@link ij.gui.PointRoi}s
	 *
	 * @see TreeStatistics#getTips()
	 * @param overlay the target overlay to hold converted point
	 */
	public void convertTips(Overlay overlay) {
		if (overlay == null) overlay = new Overlay();
		convertPoints(tStats.getTips(), overlay, Color.PINK, "EndPoint");
	}

	/**
	 * Converts the starting nodes of primary paths in the parsed pool into
	 * {@link ij.gui.PointRoi}s
	 *
	 * @param overlay the target overlay to hold converted point
	 */
	public void convertRoots(Overlay overlay) {
		if (overlay == null) overlay = new Overlay();
		final Set<PointInImage> roots = new HashSet<>();
		for (final Path p : tStats.tree.list()) {
			if (p.isPrimary())
				roots.add(p.getNode(0));
		}
		convertPoints(roots, overlay, Color.CYAN, "Root");
	}

	/**
	 * Converts paths into 2D polyline ROIs (segment paths), adding them to the
	 * overlay of the image specified in the constructor.
	 *
	 * @throws IllegalArgumentException if this RoiConverter instance is not aware
	 *                                  of any image
	 * @see #convertPaths(Overlay)
	 */
	public void convertPaths() throws IllegalArgumentException {
		convertPaths(getImpOverlay());
	}

    public void convertBranches(Overlay overlay) {
        if (overlay == null) overlay = new Overlay();
        int lastIdx = overlay.size();
        convertPaths(overlay, tStats.getBranches(), "Branch");
        appendNumericSuffixToROIs(overlay, lastIdx, overlay.size()-1);
    }

	public void convertInnerBranches(Overlay overlay) {
		if (overlay == null) overlay = new Overlay();
		int lastIdx = overlay.size();
		convertPaths(overlay, tStats.getInnerBranches(), "InnerBranch");
		appendNumericSuffixToROIs(overlay, lastIdx, overlay.size()-1);
	}

	public void convertPrimaryBranches(Overlay overlay) {
		if (overlay == null) overlay = new Overlay();
		int lastIdx = overlay.size();
		convertPaths(overlay, tStats.getPrimaryBranches(), "Prim.Branch");
		appendNumericSuffixToROIs(overlay, lastIdx, overlay.size()-1);
	}

	public void convertTerminalBranches(Overlay overlay) {
		if (overlay == null) overlay = new Overlay();
		int lastIdx = overlay.size();
		convertPaths(overlay, tStats.getTerminalBranches(), "Term.Branch");
		appendNumericSuffixToROIs(overlay, lastIdx, overlay.size()-1);
	}

	private void appendNumericSuffixToROIs(final Overlay overlay, final int from, final int to) {
		int suffix = 1;
		for (int i = from; i <= to; i++) {
			final Roi roi = overlay.get(i);
			roi.setName(String.format("%s-%04d", roi.getName(), suffix++));
		}
	}

	/**
	 * Converts all the tips associated with the parsed paths into
	 * {@link ij.gui.PointRoi}s, adding them to the overlay of the image specified
	 * in the constructor.
	 *
	 * @throws IllegalArgumentException if this RoiConverter instance is not aware
	 *                                  of any image
	 * @see #convertTips(Overlay)
	 */
	public void convertTips() throws IllegalArgumentException {
		convertTips(getImpOverlay());
	}

	/**
	 * Converts all the branch points associated with the parsed paths into
	 * {@link ij.gui.PointRoi}s, adding them to the overlay of the image specified
	 * in the constructor.
	 *
	 * @throws IllegalArgumentException if this RoiConverter instance is not aware
	 *                                  of any image
	 * @see #convertBranchPoints(Overlay)
	 */
	public void convertBranchPoints() throws IllegalArgumentException {
		convertBranchPoints(getImpOverlay());
	}

	/**
	 * Converts the starting nodes of primary paths in the parsed pool into
	 * {@link ij.gui.PointRoi}s
	 *
	 * @throws IllegalArgumentException if this RoiConverter instance is not aware
	 *                                  of any image
	 * @see #convertRoots(Overlay)
	 */
	public void convertRoots() throws IllegalArgumentException {
		convertRoots(getImpOverlay());
	}

	/**
	 * Extracts all the ROIs converted so far associated with the specified
	 * Z-plane. It is assumed that ROIs are stored in the overlay of the image
	 * specified in the constructor.
	 *
	 * @throws IllegalArgumentException if this RoiConverter instance is not aware
	 *                                  of any image
	 */
	public List<Roi> getZplaneROIs(final int zSlice) {
		return getZplaneROIs(getImpOverlay(), zSlice);
	}

	private Overlay getImpOverlay() throws IllegalArgumentException {
		if (imp == null) throw new IllegalArgumentException("Roiconverter initialized without image.");
		Overlay overlay = imp.getOverlay();
		if (overlay == null) {
			overlay = new Overlay();
			imp.setOverlay(overlay);
		}
		return overlay;
	}

	/**
	 * Converts all the branch points associated with the parsed paths into
	 * {@link ij.gui.PointRoi}s
	 *
	 * @see TreeStatistics#getBranchPoints()
	 * @param overlay the target overlay to hold converted point
	 */
	public void convertBranchPoints(Overlay overlay) {
		if (overlay == null) overlay = new Overlay();
		convertPoints(tStats.getBranchPoints(), overlay, Color.ORANGE, "BranchPoint");
	}

	/**
	 * Sets the exporting view for segment paths (XY by default).
	 *
	 * @param view either {@link #XY_PLANE}, {@link #XZ_PLANE} or {@link #ZY_PLANE}.
	 */
	public void setView(final int view) {
		if (view != XY_PLANE && view != ZY_PLANE && view != XZ_PLANE)
			throw new IllegalArgumentException("view is not a valid flag");
		this.exportPlane = view;
	}

	/**
	 * Specifies coloring of ROIs by SWC type.
	 *
	 * @param useSWCcolors if true converted ROIs are colored according to their
	 *          SWC type integer flag
	 */
	public void useSWCcolors(final boolean useSWCcolors) {
		this.useSWCcolors = useSWCcolors;
	}

	/**
	 * Sets the line width of converted segment paths. Set it to -1 to have ROIs
	 * plotted using the average diameter of the path
	 *
	 * @param width the new stroke width
	 * @see Path#getMeanRadius
	 * @see ij.gui.Roi#getStrokeWidth
	 */
	public void setStrokeWidth(final int width) {
		this.width = width;
	}

	private Color getColor(final Path p) {
		return (useSWCcolors) ? Path.getSWCcolor(p.getSWCType()) : p.getColor();
	}

	private void drawPathSegments(final Path path, final String basename, final Overlay overlay) {
		getROIs(path, basename).forEach(overlay::add);
	}

	private PolygonRoi polygonToRoi(final FloatPolygon p, final int[] impPosition,
			final String basename, final int roi_id, final Color color, final float strokeWidth)
	{
		final String sPlane = getExportPlaneAsString();
		if (p.npoints > 0) {
			if (p.npoints == 1) {
				// create 1-pixel length lines for single points
				p.xpoints[0] -= 0.5f;
				p.ypoints[0] -= 0.5f;
				p.addPoint(p.xpoints[0] + 0.5f, p.ypoints[0] + 0.5f);
			}
			final PolygonRoi polyline = new PolygonRoi(p, Roi.FREELINE);
			polyline.enableSubPixelResolution();
			// polyline.fitSplineForStraightening();
			polyline.setStrokeColor(color);
			polyline.setStrokeWidth(strokeWidth);
			final String name = basename.replaceAll("\\s", "");
			if (twoD)
				polyline.setName(String.format("%s-%04d", name, roi_id));
			else
				polyline.setName(String.format("%s-%s-%04d-%04d", name, sPlane, impPosition[1], roi_id));
			setPosition(polyline, impPosition);
			return polyline;
		}
		return null;
	}

	private void setPosition(final Roi roi, final int[] positions) {
		if (positions == null || positions.length == 0)
			roi.setPosition(0);
		else if (nChannels > 1 || nFrames > 1)
			roi.setPosition(positions[0], positions[1], positions[2]);
		else if (!twoD)
			roi.setPosition(positions[1]);
		else
			roi.setPosition(0);
	}

	/* this will aggregate all points into a single multipoint ROI */
	private void convertPoints(final Set<PointInImage> points,
		final Overlay overlay, final Color color, final String id)
	{
		if (points.isEmpty()) return;
		final SNTPointRoi roi = new SNTPointRoi();
		final String sPlane = getExportPlaneAsString();
		for (final PointInImage p : points) {
			final Path path = p.onPath;
			if (path == null) {
				SNTUtils.log("Converting path failed. Skipping it..." + p);
				continue;
			}
			final PointInCanvas pp = p.getUnscaledPoint(exportPlane);
			final int[] pos = new int[] { path.getChannel(), (int) Math.round(
					pp.z + 1), path.getFrame() };
			roi.addPoint(pp.x, pp.y, pos);
		}
		roi.setStrokeColor(color);
		final String label = (roi.size() > 1) ? "s-MultiPoint" : "-SinglePoint";
		if (twoD)
			roi.setName(String.format("%s%s", id, label));
		else
			roi.setName(String.format("%s%s-%s", id, label, sPlane));
		overlay.add(roi);
	}

	private String getExportPlaneAsString() {
        return switch (exportPlane) {
            case XZ_PLANE -> "XZ";
            case ZY_PLANE -> "ZY";
            default -> "XY";
        };
	}
	
	/**
	 * With the current IJ1 API, a multi-point ROI's per-point hyperstack position is stored as a
	 * single composite stack index (see {@link ImagePlus#getStackIndex(int, int, int)}), which
	 * {@link PointRoi#addPoint(ij.ImagePlus, double, double)} normally derives by reading back
	 * {@code imp.getCurrentSlice()} right after moving {@code imp} to the desired C/Z/T - i.e., it
	 * requires a resident image, and changes its current position as a side effect. This subclass
	 * instead replicates {@code getStackIndex}'s formula directly from the C,Z,T triple via
	 * {@link PointRoi#addPoint(double, double, int)}, using the dimensions captured by the enclosing
	 * {@link RoiConverter} at construction time. This works whether an image is resident (e.g.,
	 * Stream mode, where no {@link ImagePlus} exists at all), without touching a live image's state
	 */
	private class SNTPointRoi extends PointRoi {

		private static final long serialVersionUID = 1L;

		public SNTPointRoi() {
			super(0, 0);
			deletePoint(0);
		}

		public void addPoint(final double ox, final double oy, final int[] position) {
			final int channel = Math.clamp(position[0], 1, nChannels);
			final int slice = Math.clamp(position[1], 1, nSlices);
			final int frame = Math.clamp(position[2], 1, nFrames);
			final int stackIndex = (frame - 1) * nChannels * nSlices + (slice - 1) * nChannels + channel;
			super.addPoint(ox, oy, stackIndex);
		}
	}

	/**
	 * Extracts ROIs associated with a specified Z position.
	 *
	 * @param overlay the overlay holding ROIs
	 * @param zSlice  the z-plane (1-based index)
	 * @return the sub-list of ROIs associated with the specified Z position. Note
	 *         that ROIs with a ZPosition of 0 are considered to be associated with
	 *         all Z-slices of a stack
	 */
	public static List<Roi> getZplaneROIs(final Overlay overlay, final int zSlice) {
		final List<Roi> rois = new ArrayList<>();
        for (final Roi roi : overlay) {
            // see #setPosition: In IJ1 ROIs w/ position 0 are associated with all slices of a stack
            if ((roi.hasHyperStackPosition() && roi.getZPosition() == zSlice) || roi.getPosition() == zSlice
                    || roi.getPosition() == 0) {
                rois.add(roi);
            }
        }
		return rois;
	}

	/**
	 * Extracts ROIs associated with a specified CZT position. Only ROIS with known
	 * hyperstackPosition are considered.
	 *
	 * @param overlay the overlay holding ROIs
	 * @param channel the channel (1-based index)
	 * @param zSlice the z-plane (1-based index)
	 * @param tFrame the t-frame (1-based index)
	 * @return the sub-list of ROIs associated with the specified CZT position
	 * @see Roi#hasHyperStackPosition()
	 */
	public static List<Roi> getROIs(final Overlay overlay, final int channel, final int zSlice, final int tFrame) {
		final List<Roi> rois = new ArrayList<>();
        for (final Roi roi : overlay) {
            if (roi.hasHyperStackPosition() && roi.getCPosition() == channel && roi.getZPosition() == zSlice
                    && roi.getTPosition() == tFrame) {
                rois.add(roi);
            }
        }
		return rois;
	}

	public static Roi enlarge(Roi roi, final int pixels) {
		if (roi == null || roi instanceof PointRoi)
			return roi;
		if (roi.isLine())
			roi = Roi.convertLineToArea(roi);
		try {
			final Roi enlarged = (Math.abs(pixels) < 256) ? RoiEnlarger.enlarge255(roi, pixels)
					: RoiEnlarger.enlarge(roi, pixels);
			// RoiEnlarger can return null or throw NPE for degenerate inputs (e.g., sub-pixel area ROIs, or ROIs
			// that shrink to nothing mid-iteration). Fall back to the original ROI in those cases
			return (enlarged != null) ? enlarged : roi;
		} catch (final NullPointerException ignored) {
			return roi;
		}
	}

	/**
	 * Maps a ROI from the pixel grid of one resolution level of a pyramidal dataset to the pixel grid of another.
	 * ROI coordinates are pixel edges (pixel {@code i} spans {@code [i, i+1]}) and levels are related through world
	 * space, so level spacing and origin (e.g., the half-voxel shift of downsampled N5/OME-Zarr levels) are both
	 * taken into account:
	 * {@code q = ((p - 0.5) * spacing_from + origin_from - origin_to) / spacing_to + 0.5}. A ROI that
	 * encloses a block of voxels of a fine level thus encloses the matching voxels of a coarser one, and vice versa.
	 * The Z position of the ROI (see {@link Roi#setPosition(int, int, int)}), if assigned, is mapped between levels
	 * (through the center of the slice), and the C and T positions are copied as is. Coordinates are kept in double
	 * precision, and the type of the ROI is preserved. Text, image and arrow ROIs are not supported.
	 *
	 * @param roi  the ROI, defined on the grid of {@code from}. Not modified
	 * @param from the level the ROI is defined on
	 * @param to   the level the ROI is mapped to
	 * @return a new ROI on the grid of {@code to}, or null if {@code roi} is null
	 * @throws IllegalArgumentException if the type of ROI is not supported, or a
	 *                                  level has invalid spacing
	 */
	public static Roi scale(final Roi roi, final BigDataUtils.LevelInfo from, final BigDataUtils.LevelInfo to) {
		if (roi == null)
			return null;
		final double[] a = new double[3];
		final double[] b = new double[3];
		for (int d = 0; d < 3; d++) {
			final double sf = from.spacing()[d];
			final double st = to.spacing()[d];
			if (sf <= 0 || st <= 0) {
				if (d < 2) throw new IllegalArgumentException("Invalid level spacing");
				a[d] = 1; // No usable Z spacing: the position is copied as is
				continue;
			}
			a[d] = sf / st;
			b[d] = (from.origin()[d] - to.origin()[d]) / st + 0.5 * (1 - a[d]);
		}
		return transform(roi, a, b);
	}

	/**
	 * As {@link #scale(Roi, BigDataUtils.LevelInfo, BigDataUtils.LevelInfo)}, for images read from the same source
	 * and described by their metadata (see {@link ImpUtils#getCropMetadata(ImagePlus)}), i.e., the resolution level
	 * they were read from and the position of their first voxel in the grid of that level. Levels are assumed to
	 * be block-aligned (the usual half-voxel origin shift of downsampled levels). Use
	 * {@link ImpUtils.CropMetadata#ofLevel(int, double[])} to describe the whole volume at a level.
	 *
	 * @param roi  the ROI, defined on the grid of {@code from}. Not modified
	 * @param from the grid the ROI is defined on
	 * @param to   the grid the ROI is mapped to
	 * @return a new ROI on the grid of {@code to}, or null if {@code roi} is null
	 * @throws IllegalArgumentException if the type of ROI is not supported, or a downsampling factor is invalid
	 */
	public static Roi scale(final Roi roi, final ImpUtils.CropMetadata from, final ImpUtils.CropMetadata to) {
		if (roi == null)
			return null;
		final double[][] ab = from.mappingTo(to);
		return transform(roi, ab[0], ab[1]);
	}

	// Maps the ROI through q = a * p + b (per axis, in pixel-edge coordinates), including its Z position
	private static Roi transform(final Roi roi, final double[] a, final double[] b) {
		if (roi instanceof TextRoi || roi instanceof ImageRoi || roi instanceof Arrow)
			throw new IllegalArgumentException("Unsupported ROI type: " + roi.getClass().getSimpleName());
		final double sx = a[0];
		final double sy = a[1];
		final double dx = b[0];
		final double dy = b[1];
		if (sx == 1 && sy == 1 && dx == 0 && dy == 0 && a[2] == 1 && b[2] == 0)
			return (Roi) roi.clone();

		final Roi out;
		if (roi instanceof final ShapeRoi sr) {
			// Shape coordinates are relative to the bounds of the ROI
			final Rectangle bounds = sr.getBounds();
			final AffineTransform at = new AffineTransform(sx, 0, 0, sy, dx, dy);
			at.translate(bounds.x, bounds.y);
			out = new ShapeRoi(at.createTransformedShape(sr.getShape()));
		} else {
			switch (roi.getType()) {
			case Roi.RECTANGLE, Roi.OVAL -> {
				final Rectangle2D.Double bounds = roi.getFloatBounds();
				final double x = bounds.x * sx + dx;
				final double y = bounds.y * sy + dy;
				final double w = bounds.width * sx;
				final double h = bounds.height * sy;
				out = (roi.getType() == Roi.OVAL) ? new OvalRoi(x, y, w, h) : new Roi(x, y, w, h);
				if (roi.getType() == Roi.RECTANGLE)
					out.setCornerDiameter((int) Math.round(roi.getCornerDiameter() * 0.5 * (sx + sy)));
			}
			case Roi.POINT, Roi.LINE, Roi.POLYGON, Roi.FREEROI, Roi.TRACED_ROI, Roi.POLYLINE, Roi.FREELINE,
					Roi.ANGLE -> {
				final FloatPolygon fp = roi.getFloatPolygon();
				final float[] xs = new float[fp.npoints];
				final float[] ys = new float[fp.npoints];
				for (int i = 0; i < fp.npoints; i++) {
					xs[i] = (float) (fp.xpoints[i] * sx + dx);
					ys[i] = (float) (fp.ypoints[i] * sy + dy);
				}
				if (roi.getType() == Roi.POINT) {
					out = new PointRoi(xs, ys, fp.npoints);
					((PointRoi) out).setPointType(((PointRoi) roi).getPointType());
					((PointRoi) out).setSize(((PointRoi) roi).getSize());
				} else if (roi.getType() == Roi.LINE) {
					out = new Line(xs[0], ys[0], xs[1], ys[1]);
				} else {
					// Scaled traced ROIs no longer lie on the pixel grid
					final int type = (roi.getType() == Roi.TRACED_ROI) ? Roi.POLYGON : roi.getType();
					out = new PolygonRoi(xs, ys, fp.npoints, type);
				}
			}
			default -> throw new IllegalArgumentException("Unsupported ROI type: " + roi.getTypeAsString());
			}
		}
		out.copyAttributes(roi);
		if (roi.hasHyperStackPosition()) {
			final int z = roi.getZPosition();
			out.setPosition(roi.getCPosition(), (z > 0) ? scaleSlice(z, a[2], b[2]) : 0, roi.getTPosition());
		} else if (roi.getPosition() > 0) {
			out.setPosition(scaleSlice(roi.getPosition(), a[2], b[2]));
		}
		return out;
	}

	// Slices (1-based) are mapped through their center
	private static int scaleSlice(final int slice, final double a, final double b) {
		return Math.max(1, (int) Math.floor(a * (slice - 0.5) + b) + 1);
	}

	public static Roi combine(final List<Roi> rois) {
		// from RoiManager#combine
		if (rois.size() == 1) {
			return rois.getFirst();
		}
		final long nPoints = rois.stream().filter(roi -> roi.getType() == Roi.POINT).count();
		if (nPoints == rois.size()) {
			return combinePoints(rois);
		}
		return combineNonPoints(rois);
	}

    public static Roi convert(final Collection<Path> paths, final ImagePlus imp) {
        final RoiConverter converter = new RoiConverter(paths, imp);
        final Overlay holdingOverlay = new Overlay();
        converter.convertPaths(holdingOverlay);
        return combine(Arrays.asList(holdingOverlay.toArray()));
    }

    /**
     * Creates a grouped {@link PointRoi} from a list of
     * {@link Detection}s. Each detection's pixel coordinates
     * and stack position are computed via {@link Detection#xyzct()}.
     *
     * @param detections the detections to convert
     * @param imp        the image used to resolve stack positions (channel, Z, frame)
     * @param name       the ROI name, or {@code null} for no name
     * @param color      the stroke color, or {@code null} for default
     * @return a PointRoi containing all detection points with per-point Z positions
     * @throws IllegalArgumentException if detections or imp is null
     */
    public static PointRoi toPointRoi(final List<Detection> detections,
                                       final ImagePlus imp, final String name, final Color color) {
        if (detections == null || imp == null)
            throw new IllegalArgumentException("detections and image cannot be null");
        final PointRoi roi = new PointRoi();
        for (final Detection d : detections) {
            final double[] loc = d.xyzct();
            final int zSlice = (int) Math.round(loc[2]) + 1;
            final int stackPos = imp.getStackIndex((int) loc[3], zSlice, (int) loc[4]);
            roi.addPoint(loc[0], loc[1], stackPos);
        }
        if (name != null) roi.setName(name);
        if (color != null) roi.setStrokeColor(color);
        return roi;
    }

    public static Roi get2DBoundingBox(final Collection<Path> paths, final int exportPlane) {
        final BoundingBox box = new BoundingBox();
        paths.forEach(path -> box.append(path.getUnscaledNodes().iterator()) );
        final PointInImage ori = box.origin();
        final PointInImage oriOpp = box.originOpposite();
        switch (exportPlane) {
            case XY_PLANE -> {
                final Roi roi = new Roi(ori.x, ori.y, (oriOpp.x - ori.x), (oriOpp.y - ori.y));
                roi.setPosition((int) ((oriOpp.z - ori.z) / 2) + 1);
                return roi;
            }
            case XZ_PLANE -> {
                final Roi roi = new Roi(ori.x, ori.z, (oriOpp.x - ori.x), (oriOpp.z - ori.z));
                roi.setPosition((int) ((oriOpp.y - ori.y) / 2) + 1);
                return roi;
            }
            case ZY_PLANE -> {
                final Roi roi = new Roi(ori.z, ori.y, (oriOpp.z - ori.z), (oriOpp.y - ori.y));
                roi.setPosition((int) ((oriOpp.x - ori.x) / 2) + 1);
                return roi;
            }
            default -> throw new IllegalArgumentException("exportPlane is not valid");
        }
    }

	/**
	 * Retrieves the radius of a circle with the same area of the specified area ROI.
	 * 
	 * @param imp     The image associated with the ROI
	 * @param areaRoi The input area ROI
	 * @return the radius (in calibrated units) of a circle with the same area of
	 *         {@code areaRoi}
	 */
	public static double getFittedRadius(final ImagePlus imp, final Roi areaRoi) {
		if (!areaRoi.isArea())
			throw new IllegalArgumentException("Only area ROIs supported");
		final Roi existingRoi = imp.getRoi();
		final ImageProcessor ip = imp.getProcessor();
		ip.setRoi(areaRoi);
		final ImageStatistics stats = ImageStatistics.getStatistics(ip, Measurements.AREA, null);
		imp.setRoi(existingRoi);
		final double scaling = (imp.getCalibration().pixelWidth + imp.getCalibration().pixelHeight) / 2;
		final double r = Math.sqrt(stats.pixelCount / Math.PI);
		return r * scaling;
	}

	private static Roi combineNonPoints(final List<Roi> rois) {
		ShapeRoi s1 = null;
		ShapeRoi s2 = null;
        final List<Integer> cPositions= new ArrayList<>();
        final List<Integer> zPositions= new ArrayList<>();
        final List<Integer> tPositions= new ArrayList<>();
        for (Roi roi : rois) {
            cPositions.add(roi.getCPosition());
            zPositions.add(roi.getZPosition());
            tPositions.add(roi.getTPosition());
			try {
				if (!roi.isArea() && roi.getType() != Roi.POINT)
					roi = Roi.convertLineToArea(roi);
				if (s1 == null) {
					if (roi instanceof ShapeRoi)
						s1 = (ShapeRoi) roi.clone();
					else
						s1 = new ShapeRoi(roi);
				} else {
					if (roi instanceof ShapeRoi)
						s2 = (ShapeRoi) roi;
					else
						s2 = new ShapeRoi(roi);
					s1.or(s2);
				}
			} catch (final NullPointerException ex) {
				SNTUtils.log("Skipping " + roi + " an exception occurred " + ex.getMessage());
			}
		}
        if (s1 == null) return null;
        s1.setPosition((int) cPositions.stream().mapToInt(Integer::intValue).average().orElse(1d),
                (int) zPositions.stream().mapToInt(val -> val).average().orElse(1d),
                (int) tPositions.stream().mapToInt(val -> val).average().orElse(1d));
		return s1.trySimplify();
	}

	private static Roi combinePoints(final List<Roi> rois) {
		final FloatPolygon fp = new FloatPolygon();
		for (final Roi roi : rois) {
			final FloatPolygon fpi = roi.getFloatPolygon();
			for (int i = 0; i < fpi.npoints; i++)
				fp.addPoint(fpi.xpoints[i], fpi.ypoints[i]);
		}
		return new PointRoi(fp);
	}

	public static double[] get2dCentroid(final Roi roi) {
		if (roi == null) return null;
		final double[] pixelCoords;
		if (roi.getType() == Roi.POINT) {
			// Point ROI: use direct coordinates
			pixelCoords = new double[]{roi.getXBase(), roi.getYBase()};
		} else if (roi.isArea()) {
			// Area ROI: use contour centroid
			final double[] centroid = roi.getContourCentroid();
			if (centroid == null || centroid.length < 2) return null;
			pixelCoords = centroid;
		} else {
			// Line or other: use bounds center
			final Rectangle2D bounds = roi.getFloatBounds();
			pixelCoords = new double[]{bounds.getCenterX(), bounds.getCenterY()};
		}
		return pixelCoords;
	}

	/**
	 * Extracts centroids from a collection of ROIs as integer pixel
	 * coordinates. Each centroid is computed via {@link #get2dCentroid(Roi)}
	 * and rounded to the nearest pixel. The Z coordinate is derived from
	 * {@link Roi#getZPosition()}: ROIs associated with a specific slice
	 * produce a 0-indexed Z value ({@code getZPosition() - 1}); ROIs not
	 * associated with a particular slice ({@code getZPosition() == 0})
	 * produce {@code z = -1}, indicating that the Z position is unresolved
	 * and should be determined by the caller. Null ROIs or ROIs whose
	 * centroid cannot be determined are silently skipped.
	 *
	 * @param rois the ROIs to extract centroids from
	 * @return list of {@code long[]{x, y, z}} pixel coordinates (z is
	 *         0-indexed, or {@code -1} if the ROI has no slice association),
	 *         one per valid ROI (may be smaller than input if some ROIs are
	 *         null/invalid)
	 * @see #get2dCentroid(Roi)
	 * @see Roi#getZPosition()
	 */
	public static List<long[]> getCentroids(final Collection<Roi> rois) {
		if (rois == null || rois.isEmpty()) return Collections.emptyList();
		final List<long[]> centroids = new ArrayList<>(rois.size());
		for (final Roi roi : rois) {
			final double[] c = get2dCentroid(roi);
			if (c != null && c.length >= 2) {
				final int z = roi.getZPosition() - 1; // 1-based to 0-based; 0 becomes -1 (unresolved)
				centroids.add(new long[]{Math.round(c[0]), Math.round(c[1]), z});
			}
		}
		return centroids;
	}

	/**
	 * Gets the ROIs selected in the ROI Manager (all of them if none is selected),
	 * or the ROI of the specified image if the manager is empty or not open.
	 *
	 * @param fallback the image whose ROI is used when the manager has none. Can be null
	 * @return the ROIs found (empty if none)
	 */
	public static List<Roi> getSelectedRois(final ImagePlus fallback) {
		final RoiManager rm = RoiManager.getInstance();
		final List<Roi> rois = new ArrayList<>();
		if (rm != null) Collections.addAll(rois, rm.getSelectedRoisAsArray());
		if (rois.isEmpty() && fallback != null && fallback.getRoi() != null)
			rois.add(fallback.getRoi());
		return rois;
	}

	/**
	 * Checks whether the ROI Manager is open.
	 *
	 * @return true if the ROI Manager is open
	 */
	public static boolean isRoiManagerOpen() {
		return RoiManager.getInstance2() != null;
	}

	/**
	 * Gets the number of ROIs in the ROI Manager.
	 *
	 * @return the ROI count, or 0 if the manager is closed
	 */
	public static int getRoiManagerCount() {
		final RoiManager rm = RoiManager.getInstance2();
		return (rm == null) ? 0 : rm.getCount();
	}

	/**
	 * Gets all the ROIs in the ROI Manager, regardless of selection.
	 *
	 * @return the ROIs (empty if the manager is closed or empty)
	 */
	public static List<Roi> getManagerRois() {
		final RoiManager rm = RoiManager.getInstance2();
		return (rm == null) ? new ArrayList<>() : new ArrayList<>(Arrays.asList(rm.getRoisAsArray()));
	}

	/**
	 * Adds ROIs to the ROI Manager, opening it if needed.
	 *
	 * @param rois the ROIs to be added
	 */
	public static void addToRoiManager(final Collection<? extends Roi> rois) {
		RoiManager rm = RoiManager.getInstance2();
		if (rm == null) rm = new RoiManager();
		for (final Roi roi : rois) rm.addRoi(roi);
	}

	/** Removes all ROIs from the ROI Manager (no-op if the manager is closed). */
	public static void resetRoiManager() {
		final RoiManager rm = RoiManager.getInstance2();
		if (rm != null) rm.reset();
	}

	/**
	 * Sorts the ROIs of the ROI Manager by name and displays them on the active image
	 * (no-op if the manager is closed).
	 *
	 * @param labels whether ROI labels should be displayed
	 */
	public static void sortAndShowAll(final boolean labels) {
		final RoiManager rm = RoiManager.getInstance2();
		if (rm == null) return;
		rm.runCommand("sort");
		rm.runCommand(labels ? "show all" : "show all without labels");
	}

	/**
	 * Makes the ROI Manager visible, displaying its ROIs on the specified image
	 * (no-op if the manager is closed).
	 *
	 * @param imp the image on which ROIs are displayed
	 */
	public static void showRoiManager(final ImagePlus imp) {
		final RoiManager rm = RoiManager.getInstance2();
		if (rm == null) return;
		rm.runCommand(imp, "Show All");
		rm.setVisible(true);
	}

	/**
	 * Appends the ROIs of a ROI file ({@code .roi} or {@code .zip}) to the ROI
	 * Manager, opening it if needed.
	 *
	 * @param file the file to be opened
	 * @return true if at least one ROI was added
	 */
	public static boolean openInRoiManager(final File file) {
		RoiManager rm = RoiManager.getInstance2();
		if (rm == null) rm = new RoiManager();
		final int before = rm.getCount();
		rm.runCommand("Open", file.getAbsolutePath());
		return rm.getCount() > before;
	}

	/**
	 * Saves all the ROIs of the ROI Manager to a zip file, preserving the current
	 * selection.
	 *
	 * @param file the destination file
	 * @return true if saved successfully, false otherwise (including if the manager
	 *         is closed)
	 */
	public static boolean saveRoiManager(final File file) {
		final RoiManager rm = RoiManager.getInstance2();
		if (rm == null) return false;
		final int[] selected = rm.getSelectedIndexes();
		rm.deselect();
		final boolean saved = rm.save(file.getAbsolutePath());
		rm.setSelectedIndexes(selected);
		return saved;
	}

	/**
	 * Maps several ROIs between pixel grids, see
	 * {@link #scale(Roi, ImpUtils.CropMetadata, ImpUtils.CropMetadata)}. ROIs of
	 * unsupported type are skipped (and logged).
	 *
	 * @param rois   the ROIs to be mapped
	 * @param from   the grid the ROIs are defined on
	 * @param to     the target grid
	 * @param suffix text appended to the name of each mapped ROI (e.g., " (level 2)"). Can be null
	 * @return the mapped ROIs. Its size is smaller than that of {@code rois} if any was skipped
	 */
	public static List<Roi> scale(final Collection<Roi> rois, final ImpUtils.CropMetadata from,
			final ImpUtils.CropMetadata to, final String suffix) {
		final List<Roi> scaled = new ArrayList<>(rois.size());
		for (final Roi roi : rois) {
			try {
				final Roi s = scale(roi, from, to);
				s.setName(((roi.getName() == null) ? "ROI" : roi.getName()) + ((suffix == null) ? "" : suffix));
				scaled.add(s);
			} catch (final IllegalArgumentException ex) {
				SNTUtils.log("Skipped ROI '" + roi.getName() + "': " + ex.getMessage());
			}
		}
		return scaled;
	}

	public static boolean saveRoisToZip(final List<Roi> rois, final File file) {
		try (final ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(file))) {
			int count = 0;
			for (final Roi roi : rois) {
				String name = roi.getName();
				if (name == null || name.isEmpty()) {
					name = String.format("roi_%04d", count);
				}
				zos.putNextEntry(new ZipEntry(name + ".roi"));
				byte[] bytes = RoiEncoder.saveAsByteArray(roi);
				zos.write(bytes);
				zos.closeEntry();
				count++;
			}
			return true;
		} catch (final IOException e) {
			SNTUtils.error("Failed to save ROIs", e);
			return false;
		}
	}

	/**
	 * Loads the ROIs stored in a file: either a single ImageJ ROI file ({@code .roi}) or a zip archive of them
	 * (e.g., a ROI set saved by the ROI Manager or by {@link #saveRoisToZip(List, File)}). Reading errors are
	 * logged, not thrown.
	 *
	 * @param file the {@code .roi} or {@code .zip} file
	 * @return the ROIs read (empty if none could be read)
	 */
	public static List<Roi> loadRois(final File file) {
		if (file == null || !file.isFile()) return new ArrayList<>();
		if (IOUtils.getType(file) == IOUtils.FileType.ZIP) return loadRoisFromZip(file);
		final List<Roi> rois = new ArrayList<>();
		try {
			final Roi roi = new RoiDecoder(file.getAbsolutePath()).getRoi();
			if (roi != null) rois.add(roi);
		} catch (final IOException | RuntimeException ex) {
			SNTUtils.error("Failed to load ROI from " + file.getName(), ex);
		}
		return rois;
	}

	public static List<Roi> loadRoisFromZip(final File zipFile) {
		final List<Roi> rois = new ArrayList<>();
		try (final ZipInputStream zis = new ZipInputStream(new FileInputStream(zipFile))) {
			ZipEntry entry;
			while ((entry = zis.getNextEntry()) != null) {
				if (entry.getName().endsWith(".roi")) {
					final byte[] bytes = zis.readAllBytes();
					final Roi roi = RoiDecoder.openFromByteArray(bytes);
					if (roi != null) rois.add(roi);
				}
				zis.closeEntry();
			}
		} catch (final IOException e) {
			SNTUtils.error("Failed to load ROIs", e);
		}
		return rois;
	}

}
