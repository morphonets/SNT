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

import static org.junit.Assert.*;

import java.awt.Color;
import java.awt.geom.Rectangle2D;

import org.junit.Test;

import ij.gui.EllipseRoi;
import ij.gui.Line;
import ij.gui.OvalRoi;
import ij.gui.PointRoi;
import ij.gui.PolygonRoi;
import ij.gui.Roi;
import ij.gui.ShapeRoi;
import ij.gui.TextRoi;
import sc.fiji.snt.util.BigDataUtils.LevelInfo;
import sc.fiji.snt.util.ImpUtils.CropMetadata;

/**
 * Tests for {@link RoiConverter#scale(Roi, LevelInfo, LevelInfo)}
 */
public class RoiConverterScaleTest {

	private static final double EPS = 1e-6;

	// Full resolution, and a 2x downsampled level with the half-voxel origin shift of N5/OME-Zarr pyramids
	private static final LevelInfo L0 = new LevelInfo(0, new long[] { 1000, 1000, 100 }, new double[] { 1, 1, 2 },
			new double[] { 0, 0, 0 });
	private static final LevelInfo L1 = new LevelInfo(1, new long[] { 500, 500, 100 }, new double[] { 2, 2, 2 },
			new double[] { 0.5, 0.5, 0 });

	private static void assertBounds(final Roi roi, final double x, final double y, final double w, final double h) {
		final Rectangle2D.Double b = roi.getFloatBounds();
		assertEquals("x", x, b.x, EPS);
		assertEquals("y", y, b.y, EPS);
		assertEquals("width", w, b.width, EPS);
		assertEquals("height", h, b.height, EPS);
	}

	@Test
	public void testNull() {
		assertNull(RoiConverter.scale(null, L0, L1));
	}

	@Test
	public void testRectangle() {
		final Roi scaled = RoiConverter.scale(new Roi(100, 50, 40, 20), L0, L1);
		assertEquals(Roi.RECTANGLE, scaled.getType());
		// Edges of the block of pixels [100, 140) of L0 are those of the block [50, 70) of L1
		assertBounds(scaled, 50, 25, 20, 10);
	}

	@Test
	public void testRoundTrip() {
		final Roi roi = new Roi(100, 50, 40, 20);
		assertBounds(RoiConverter.scale(RoiConverter.scale(roi, L0, L1), L1, L0), 100, 50, 40, 20);
	}

	@Test
	public void testSameLevelReturnsCopy() {
		final Roi roi = new Roi(10, 20, 30, 40);
		final Roi copy = RoiConverter.scale(roi, L0, L0);
		assertNotSame(roi, copy);
		assertBounds(copy, 10, 20, 30, 40);
	}

	@Test
	public void testOriginalIsNotModified() {
		final Roi roi = new Roi(100, 50, 40, 20);
		RoiConverter.scale(roi, L0, L1);
		assertBounds(roi, 100, 50, 40, 20);
	}

	@Test
	public void testAnisotropicSpacing() {
		// With the half-voxel origin shift of each axis: 0.5 * (f - 1) * spacing_L0
		final LevelInfo aniso = new LevelInfo(1, new long[] { 500, 250, 100 }, new double[] { 2, 4, 2 },
				new double[] { 0.5, 1.5, 0 });
		assertBounds(RoiConverter.scale(new Roi(100, 100, 40, 40), L0, aniso), 50, 25, 20, 10);
	}

	@Test
	public void testOval() {
		final Roi scaled = RoiConverter.scale(new OvalRoi(10, 10, 30, 30), L0, L1);
		assertEquals(Roi.OVAL, scaled.getType());
		assertBounds(scaled, 5, 5, 15, 15);
	}

	@Test
	public void testPolygonKeepsType() {
		final float[] xs = { 0, 10, 10 };
		final float[] ys = { 0, 0, 10 };
		final Roi scaled = RoiConverter.scale(new PolygonRoi(xs, ys, 3, Roi.POLYGON), L0, L1);
		assertEquals(Roi.POLYGON, scaled.getType());
		assertBounds(scaled, 0, 0, 5, 5);
	}

	@Test
	public void testPolylineKeepsType() {
		final float[] xs = { 0, 10, 20 };
		final float[] ys = { 0, 10, 0 };
		final Roi scaled = RoiConverter.scale(new PolygonRoi(xs, ys, 3, Roi.POLYLINE), L0, L1);
		assertEquals(Roi.POLYLINE, scaled.getType());
		assertEquals(3, scaled.getFloatPolygon().npoints);
	}

	@Test
	public void testLine() {
		final Roi scaled = RoiConverter.scale(new Line(0, 0, 10, 20), L0, L1);
		assertEquals(Roi.LINE, scaled.getType());
		assertBounds(scaled, 0, 0, 5, 10);
	}

	@Test
	public void testPoints() {
		final PointRoi roi = new PointRoi(new float[] { 10, 20 }, new float[] { 30, 40 });
		roi.setSize(3);
		final Roi scaled = RoiConverter.scale(roi, L0, L1);
		assertTrue(scaled instanceof PointRoi);
		assertEquals(3, ((PointRoi) scaled).getSize());
		final var fp = scaled.getFloatPolygon();
		assertEquals(2, fp.npoints);
		assertEquals(5, fp.xpoints[0], EPS);
		assertEquals(15, fp.ypoints[0], EPS);
		assertEquals(10, fp.xpoints[1], EPS);
		assertEquals(20, fp.ypoints[1], EPS);
	}

	@Test
	public void testEllipse() {
		final Roi roi = new EllipseRoi(0, 0, 20, 10, 0.5);
		final Rectangle2D.Double b0 = roi.getFloatBounds();
		final Rectangle2D.Double b1 = RoiConverter.scale(roi, L0, L1).getFloatBounds();
		assertEquals(b0.width / 2, b1.width, 1e-3);
		assertEquals(b0.height / 2, b1.height, 1e-3);
	}

	@Test
	public void testComposite() {
		final ShapeRoi roi = new ShapeRoi(new Roi(100, 50, 40, 20)).or(new ShapeRoi(new OvalRoi(130, 60, 30, 30)));
		final Roi scaled = RoiConverter.scale(roi, L0, L1);
		assertEquals(Roi.COMPOSITE, scaled.getType());
		final Rectangle2D.Double b = scaled.getFloatBounds();
		assertTrue(b.x <= 50 && b.x > 49);
		assertTrue(b.width >= 30 && b.width < 32);
		final Roi back = RoiConverter.scale(scaled, L1, L0);
		assertBounds(back, 100, 50, 60, 40);
	}

	@Test
	public void testCornerDiameter() {
		final Roi scaled = RoiConverter.scale(new Roi(0, 0, 20, 20, 10), L0, L1);
		assertEquals(5, scaled.getCornerDiameter());
	}

	@Test
	public void testAttributesAndPositionAreCopied() {
		final Roi roi = new Roi(100, 50, 40, 20);
		roi.setName("roi");
		roi.setStrokeColor(Color.RED);
		roi.setPosition(2, 3, 4);
		final Roi scaled = RoiConverter.scale(roi, L0, L1);
		assertEquals("roi", scaled.getName());
		assertEquals(Color.RED, scaled.getStrokeColor());
		assertTrue(scaled.hasHyperStackPosition());
		assertEquals(2, scaled.getCPosition());
		assertEquals(3, scaled.getZPosition());
		assertEquals(4, scaled.getTPosition());
	}

	@Test
	public void testUnassignedPositionStaysUnassigned() {
		final Roi scaled = RoiConverter.scale(new Roi(0, 0, 10, 10), L0, L1);
		assertFalse(scaled.hasHyperStackPosition());
		assertEquals(0, scaled.getPosition());
	}

	@Test(expected = IllegalArgumentException.class)
	public void testTextRoiNotSupported() {
		RoiConverter.scale(new TextRoi(0, 0, "text"), L0, L1);
	}

	@Test(expected = IllegalArgumentException.class)
	public void testInvalidSpacing() {
		final LevelInfo bad = new LevelInfo(1, new long[] { 1, 1, 1 }, new double[] { 0, 1, 1 }, new double[3]);
		RoiConverter.scale(new Roi(0, 0, 10, 10), L0, bad);
	}

	@Test
	public void testZPositionIsMapped() {
		// Z spacing 2 -> 4, half-voxel shift: the center of slice 5 (1-based) of L0 lies in slice 3 of the coarser level
		final LevelInfo coarseZ = new LevelInfo(1, new long[] { 1000, 1000, 50 }, new double[] { 1, 1, 4 },
				new double[] { 0, 0, 1 });
		final Roi roi = new Roi(0, 0, 10, 10);
		roi.setPosition(5);
		assertEquals(3, RoiConverter.scale(roi, L0, coarseZ).getPosition());
	}

	// Level 3 (8x8x2) image read from voxel (10, 20, 5), and the whole volume at full resolution
	private static final CropMetadata CROP_L3 = new CropMetadata(new long[] { 10, 20, 5 }, 1, 1, 3,
			new double[] { 8, 8, 2 });
	private static final CropMetadata FULL_L0 = CropMetadata.ofLevel(0, new double[] { 1, 1, 1 });

	@Test
	public void testCropMetadata() {
		final Roi roi = new Roi(5, 6, 10, 20);
		roi.setPosition(3);
		final Roi scaled = RoiConverter.scale(roi, CROP_L3, FULL_L0);
		assertBounds(scaled, 120, 208, 80, 160);
		assertEquals(16, scaled.getPosition());
		final Roi back = RoiConverter.scale(scaled, FULL_L0, CROP_L3);
		assertBounds(back, 5, 6, 10, 20);
		assertEquals(3, back.getPosition());
	}

	@Test
	public void testCropMetadataBetweenLevels() {
		final CropMetadata l2 = CropMetadata.ofLevel(2, new double[] { 4, 4, 1 });
		assertBounds(RoiConverter.scale(new Roi(5, 6, 10, 20), CROP_L3, l2), 30, 52, 20, 40);
	}

	@Test
	public void testCropMetadataAgreesWithLevelInfo() {
		// Block-aligned levels: both descriptions of the same pair of grids give the same result
		final LevelInfo l0 = new LevelInfo(0, new long[] { 1000, 1000, 100 }, new double[] { 1, 1, 1 }, new double[3]);
		final LevelInfo l3 = new LevelInfo(3, new long[] { 125, 125, 50 }, new double[] { 8, 8, 2 },
				new double[] { 3.5, 3.5, 0.5 });
		final Roi roi = new Roi(12.5, 7, 9, 11.25);
		final Roi viaInfo = RoiConverter.scale(roi, l3, l0);
		final Roi viaMeta = RoiConverter.scale(roi, CropMetadata.ofLevel(3, new double[] { 8, 8, 2 }), FULL_L0);
		final Rectangle2D.Double a = viaInfo.getFloatBounds();
		assertBounds(viaMeta, a.x, a.y, a.width, a.height);
		assertBounds(viaInfo, 100, 56, 72, 90);
	}

	@Test(expected = IllegalArgumentException.class)
	public void testInvalidDownsampling() {
		RoiConverter.scale(new Roi(0, 0, 10, 10), CROP_L3, CropMetadata.ofLevel(0, new double[] { 1, 0, 1 }));
	}
}
