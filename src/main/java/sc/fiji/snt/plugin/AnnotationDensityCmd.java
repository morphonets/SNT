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

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.scijava.command.Command;
import org.scijava.module.MutableModuleItem;
import org.scijava.plugin.Parameter;
import org.scijava.plugin.Plugin;
import org.scijava.util.ColorRGB;
import org.scijava.widget.Button;

import ij.ImagePlus;
import ij.gui.PointRoi;
import ij.gui.Roi;
import ij.process.FloatPolygon;
import net.imagej.ImageJ;
import net.imagej.display.ColorTables;
import sc.fiji.snt.analysis.RoiConverter;
import sc.fiji.snt.NearPoint;
import sc.fiji.snt.Path;
import sc.fiji.snt.SNTService;
import sc.fiji.snt.Tree;
import sc.fiji.snt.analysis.TreeColorMapper;
import sc.fiji.snt.gui.GuiUtils;
import sc.fiji.snt.gui.cmds.CommonDynamicCmd;
import sc.fiji.snt.util.PointInCanvas;
import sc.fiji.snt.util.SNTColor;

/**
 * Command for obtaining spine/varicosity/synapse/etc. counts from multipoint ROIs or
 * bookmarked locations
 *
 * @author Tiago Ferreira
 */
@Plugin(type = Command.class, label = "Compute Densities from Annotations...", initializer = "init")
public class AnnotationDensityCmd extends CommonDynamicCmd {

	private static final String MSG = "<br>Run \"Spine/Varicosity Analysis Help...\" for details on how to annotate locations.";

	@Parameter(required = false, label = "Source of Multipoint ROI(s):") // choices set by #init()
	private String roiSource;

	@Parameter(label = "Max. association distance", min = "-1", //
			description = "<HTML>The maximum allowed distance between a point and its path.<br>"
					+ "Set it to -1 to disable this option.")
	private double maxDist;

	@Parameter(required = false, label = "Path (re)coloring", choices = { "None. Retain existing path colors",
			"Contrast hues", "Color-coded: Sum", "Color-coded: Density" })
	private String colorChoice;

	@Parameter(label = "Add extracted counts to ROI Manager", //
			description = "<HTML>Generates new ROIs from the assigned counts and adds them to the ROI Manager.<br>"
					+ "This allows you to validate the extraction and ensure the assignments are correct.")
	private boolean addToManager;

	@Parameter(label = "Clear Existing Counts", callback = "wipeExistingCounts",
			description="<HTML>Resets all counts")
	private Button wipeCounts;


	@Parameter(required = true)
	private Collection<Path> paths;

	private ImagePlus imp;
	private String unit;


	@SuppressWarnings("unused")
	private void init() {
		super.init(true);
		imp = snt.getImagePlus();
		final MutableModuleItem<String> mItem = getInfo().getMutableInput("roiSource", String.class);
		final List<String> choices = new ArrayList<>(4);
		if ((!snt.isStreamMode() || snt.isMaterializedCrop()) && (imp != null && imp.getRoi() != null)) choices.add("Active ROI");
		if (ui.getBookmarkManager().getCount() > 0) choices.add("Bookmarked locations");
		if ((!snt.isStreamMode() || snt.isMaterializedCrop()) && (imp != null && imp.getOverlay() != null)) choices.add("Image overlay");
		if (RoiConverter.isRoiManagerOpen()) choices.add("ROI Manager");
		if (choices.isEmpty()) {
			abort();
		} else {
			mItem.setChoices(choices);
		}
		unit = snt.getPathAndFillManager().getBoundingBox(false).getUnit();
		final MutableModuleItem<Double> maxItem = getInfo().getMutableInput("maxDist", Double.class);
		maxItem.setLabel(maxItem.getLabel() + " (" + unit +")");
		if (maxDist == 0) maxDist = 5; // A sensible default?
	}

	@SuppressWarnings("unused")
	private void wipeExistingCounts() {
		paths.forEach(p -> p.setSpineOrVaricosityCount(0) );
		if (ui != null) ui.getPathManager().update();
	}

	private void abort() {
		resolveInput("roiSource");
		resolveInput("maxDist");
		resolveInput("addToManager");
		resolveInput("wipeCounts");
		resolveInput("paths");
		resolveInput("colorChoice");
		error("No ROIs/Bookmarks are available for extraction." + MSG);
	}

	@Override
	public void run() {
		final List<PointRoi> rois = getROIs();
		if (rois == null || rois.isEmpty())
			return; // error messages have been displayed

		final double voxelSize = snt.getMinimumSeparation();
		double unscaledSqrtDistance;
		if (Double.isNaN(maxDist) || maxDist < 0)
			unscaledSqrtDistance = Double.MAX_VALUE / 2;
		else if (maxDist == 0)
			unscaledSqrtDistance = 1.25; // < Math.sqrt(2)
		else
			unscaledSqrtDistance = maxDist / voxelSize;

		final HashMap<Path, List<PointInCanvas>> pathsToPoints = new HashMap<>();

		int matchedPoints = 0;
		int inputPoints = 0;
		for (final PointRoi roi : rois) {

			final FloatPolygon points2d = roi.getFloatPolygon();
			for (int i = 0; i < roi.size(); i++) {
				inputPoints++;
				final PointInCanvas pic = new PointInCanvas(points2d.xpoints[i], points2d.ypoints[i],
						roi.getPointPosition(i));
				final NearPoint np = snt.getPathAndFillManager().nearestPointOnAnyPath(paths, pic, unscaledSqrtDistance);
				if (np != null && np.getPath() != null) {
					matchedPoints++;
					final List<PointInCanvas> pics = pathsToPoints.get(np.getPath());
					if (pics == null) {
						final List<PointInCanvas> list = new ArrayList<>();
						list.add(pic);
						pathsToPoints.put(np.getPath(), list);
					} else {
						pics.add(pic);
					}
				}
			}
		}

		pathsToPoints.forEach((path, listOfPoints) -> path.setSpineOrVaricosityCount(listOfPoints.size()));
		try {
			// Assign tags
			if (matchedPoints > 0) ui.getPathManager().applyDefaultTags("No. of Spine/Varicosity Markers");
		} catch (final IllegalArgumentException ignore) {
			// do nothing
		}

		if (matchedPoints > 0 && colorChoice != null && colorChoice.toLowerCase().contains("contrast")) {
			final ColorRGB[] colors = SNTColor.getDistinctColors(paths.size());
			int idx = 0;
			for (final Path path : paths)
				path.setColor(colors[idx++]);
		} else if (matchedPoints > 0 && colorChoice != null && colorChoice.toLowerCase().contains("coded")) {
			final String mappingProperty = (colorChoice.toLowerCase().contains("density"))
					? TreeColorMapper.PATH_AVG_SPINE_DENSITY
					: TreeColorMapper.N_SPINES;
			new TreeColorMapper(getContext()).map(new Tree(paths), mappingProperty, ColorTables.ICE);
			if (ui != null)
				ui.getPathManager().update();
		}

		if (addToManager && matchedPoints > 0) {

			final List<Roi> newRois = new ArrayList<>();
			final int channel = (imp ==null) ? 1 : imp.getC();
			final int frame = (imp ==null) ? 1 : imp.getT();
			pathsToPoints.forEach((path, listOfPoints) -> {
				final PointRoi newRoi = new PointRoi();
				newRoi.setName(path.getName() + " Spines/Varic.");
				newRoi.setStrokeColor(path.getColor());
				//newRoi.setFillColor(path.getColor());
				newRoi.setShowLabels(true);
				newRoi.setPointType(PointRoi.DOT);
				newRoi.setSize(5);
				listOfPoints.forEach(pic -> {
					if (imp == null) {
						newRoi.addPoint(pic.x, pic.y);
					} else {
						imp.setPositionWithoutUpdate(channel, (int) pic.z, frame);
						newRoi.addPoint(imp, pic.x, pic.y);
					}
				});
				newRois.add(newRoi);
			});
			RoiConverter.addToRoiManager(newRois);
			RoiConverter.showRoiManager(imp);
		}

		if (matchedPoints == 0 && roiSource.contains("Active") && imp != null && imp.getRoi() == null)
			imp.restoreRoi();
		if (matchedPoints < inputPoints) {
			msg(String.format(
					"%d/%d points were not matched. Perhaps the specified distance of %.1f %s is too stringent and should be increased?",
					inputPoints - matchedPoints, inputPoints, maxDist, unit), "Incomplete Extraction");
		}
		resetUI();
	}

	private List<PointRoi> getROIs() {
		if (roiSource == null) {
			return null; // error already occurred
		} else if (roiSource.toLowerCase().contains("active")) {
			if (imp == null || imp.getRoi() == null || !(imp.getRoi() instanceof PointRoi)) {
				error("No active multipoint ROI(s) exist." + MSG);
				return null;
			}
			return Collections.singletonList((PointRoi) imp.getRoi());
		} else if (roiSource.toLowerCase().contains("overlay")) {
			if (imp == null || imp.getOverlay() == null) {
				error("The image overlay is not accessible." + MSG);
				return null;
			}
			return assemblePointRoiList(imp.getOverlay().iterator(), "Image overlay");
		} else if (roiSource.toLowerCase().contains("manager")) {
			if (!RoiConverter.isRoiManagerOpen()) {
				error("Roi Manager is not available. " + MSG);
				return null;
			}
			return assemblePointRoiList(RoiConverter.getManagerRois().iterator(), "Roi Manager");
		}  else if (roiSource.toLowerCase().contains("bookmark")) {
			if (ui.getBookmarkManager().getCount() < 1) {
				//ui.selectTab("Bookmarks");
				error("The list of bookmarked coordinates is empty. " + MSG);
				return null;
			}
			return ui.getBookmarkManager().getROIs(false).stream().map(r -> (PointRoi) r)
					.collect(Collectors.toList());
		}
		return null;
	}

	private List<PointRoi> assemblePointRoiList(final Iterator<Roi> roiIterator, final String sourceDescription) {
		final List<PointRoi> points = new ArrayList<>();
		while (roiIterator.hasNext()) {
			final Roi roi = roiIterator.next();
			if (roi instanceof PointRoi)
				points.add((PointRoi) roi);
		}
		if (points.isEmpty()) {
			error(sourceDescription + " does not contain multi-point ROIs." + MSG);
		}
		return points;
	}

	/* IDE debug method **/
	public static void main(final String[] args) {
		GuiUtils.LAF.setLookAndFeel();
		final ImageJ ij = new ImageJ();
		ij.ui().showUI();
		final SNTService sntService = ij.context().getService(SNTService.class);
		final Tree tree = sntService.demoTrees().getFirst();
		final Map<String, Object> input = new HashMap<>();
		input.put("paths", tree.list());
		ij.command().run(AnnotationDensityCmd.class, true, input);
	}
}
