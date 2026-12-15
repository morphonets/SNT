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

package sc.fiji.snt.util;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

import net.imglib2.FinalInterval;
import net.imglib2.RandomAccess;
import net.imglib2.img.Img;
import net.imglib2.img.array.ArrayImgs;
import net.imglib2.type.numeric.integer.UnsignedShortType;
import net.imglib2.type.numeric.real.FloatType;
import sc.fiji.snt.util.ImgUtils.LabelReduction;
import sc.fiji.snt.util.ImpUtils.CropMetadata;

/**
 * Tests for {@link ImgUtils#rescaleLabels} and the grid mapping of {@link CropMetadata}
 */
public class RescaleLabelsTest {

	private static Img<UnsignedShortType> image(final long[] dims, final int[][][] values) {
		final Img<UnsignedShortType> img = ArrayImgs.unsignedShorts(dims);
		final RandomAccess<UnsignedShortType> ra = img.randomAccess();
		for (int z = 0; z < values.length; z++)
			for (int y = 0; y < values[z].length; y++)
				for (int x = 0; x < values[z][y].length; x++) {
					ra.setPosition(new long[] { x, y, z });
					ra.get().set(values[z][y][x]);
				}
		return img;
	}

	private static int[] row(final Img<UnsignedShortType> img, final long y, final long z) {
		final int[] row = new int[(int) img.dimension(0)];
		final RandomAccess<UnsignedShortType> ra = img.randomAccess();
		for (int x = 0; x < row.length; x++) {
			ra.setPosition(new long[] { x, y, z });
			row[x] = ra.get().get();
		}
		return row;
	}

	@Test
	public void testUpscaleIsNearestNeighbor() {
		final Img<UnsignedShortType> src = image(new long[] { 4, 2, 1 }, new int[][][] { { { 1, 0, 2, 2 }, { 0, 3, 0, 4 } } });
		final double[] a = { 2, 2, 1 };
		final double[] b = { 0, 0, 0 };
		final FinalInterval target = ImgUtils.mapFootprint(src, a, b);
		assertArrayEquals(new long[] { 8, 4, 1 }, target.dimensionsAsLongArray());
		final Img<UnsignedShortType> out = ImgUtils.rescaleLabels(src, a, b, target, LabelReduction.MAJORITY);
		assertArrayEquals(new int[] { 1, 1, 0, 0, 2, 2, 2, 2 }, row(out, 0, 0));
		assertArrayEquals(new int[] { 1, 1, 0, 0, 2, 2, 2, 2 }, row(out, 1, 0));
		assertArrayEquals(new int[] { 0, 0, 3, 3, 0, 0, 4, 4 }, row(out, 2, 0));
		assertArrayEquals(new int[] { 0, 0, 3, 3, 0, 0, 4, 4 }, row(out, 3, 0));
	}

	private static Img<UnsignedShortType> thinStructureImage() {
		final int[][][] v = new int[2][4][8];
		v[0][0][0] = 7; // Alone in its 2x2x2 block
		for (int z = 0; z < 2; z++)
			for (int y = 0; y < 2; y++)
				for (int x = 2; x < 4; x++)
					v[z][y][x] = 5;
		v[1][1][3] = 9; // Minority in its block
		return image(new long[] { 8, 4, 2 }, v);
	}

	@Test
	public void testDownscaleMajority() {
		final Img<UnsignedShortType> src = thinStructureImage();
		final double[] a = { 0.5, 0.5, 0.5 };
		final double[] b = { 0, 0, 0 };
		final FinalInterval target = ImgUtils.mapFootprint(src, a, b);
		assertArrayEquals(new long[] { 4, 2, 1 }, target.dimensionsAsLongArray());
		final Img<UnsignedShortType> out = ImgUtils.rescaleLabels(src, a, b, target, LabelReduction.MAJORITY);
		assertArrayEquals(new int[] { 0, 5, 0, 0 }, row(out, 0, 0));
	}

	@Test
	public void testDownscaleForegroundKeepsThinStructures() {
		final Img<UnsignedShortType> src = thinStructureImage();
		final double[] a = { 0.5, 0.5, 0.5 };
		final double[] b = { 0, 0, 0 };
		final Img<UnsignedShortType> out = ImgUtils.rescaleLabels(src, a, b, ImgUtils.mapFootprint(src, a, b),
				LabelReduction.FOREGROUND);
		assertArrayEquals(new int[] { 7, 5, 0, 0 }, row(out, 0, 0));
	}

	@Test
	public void testNoNewLabelsAreCreated() {
		// Ratio 2/3: blocks of 1 or 2 voxels, with the two voxels of a block never averaged
		final Img<UnsignedShortType> src = image(new long[] { 5, 1, 1 }, new int[][][] { { { 1, 2, 3, 4, 5 } } });
		final double[] a = { 2.0 / 3, 1, 1 };
		final double[] b = { 0, 0, 0 };
		final FinalInterval target = ImgUtils.mapFootprint(src, a, b);
		assertArrayEquals(new long[] { 4, 1, 1 }, target.dimensionsAsLongArray());
		final Img<UnsignedShortType> out = ImgUtils.rescaleLabels(src, a, b, target, LabelReduction.MAJORITY);
		assertArrayEquals(new int[] { 1, 2, 4, 5 }, row(out, 0, 0));
	}

	@Test
	public void testTargetOutsideTheSourceIsBackground() {
		final Img<UnsignedShortType> src = image(new long[] { 2, 1, 1 }, new int[][][] { { { 4, 6 } } });
		final double[] a = { 2, 1, 1 };
		final double[] b = { 0, 0, 0 };
		final FinalInterval target = new FinalInterval(new long[] { -2, 0, 0 }, new long[] { 5, 0, 0 });
		final Img<UnsignedShortType> out = ImgUtils.rescaleLabels(src, a, b, target, LabelReduction.MAJORITY);
		assertArrayEquals(new int[] { 0, 0, 4, 4, 6, 6, 0, 0 }, row(out, 0, 0));
	}

	@Test
	public void testFootprintWithOffset() {
		final Img<UnsignedShortType> src = ArrayImgs.unsignedShorts(4, 2, 1);
		final FinalInterval target = ImgUtils.mapFootprint(src, new double[] { 2, 2, 1 }, new double[] { 8, 0, 0 });
		assertArrayEquals(new long[] { 8, 0, 0 }, target.minAsLongArray());
		assertArrayEquals(new long[] { 15, 3, 0 }, target.maxAsLongArray());
	}

	@Test
	public void testGridMapping() {
		// Level 3 (8x8x2) image read from voxel (10, 20, 5), to the whole volume at full resolution
		final CropMetadata from = new CropMetadata(new long[] { 10, 20, 5 }, 1, 1, 3, new double[] { 8, 8, 2 });
		final double[][] ab = from.mappingTo(CropMetadata.ofLevel(0, new double[] { 1, 1, 1 }));
		assertArrayEquals(new double[] { 8, 8, 2 }, ab[0], 1e-9);
		assertArrayEquals(new double[] { 80, 160, 10 }, ab[1], 1e-9);
		// And back
		final double[][] back = CropMetadata.ofLevel(0, new double[] { 1, 1, 1 }).mappingTo(from);
		assertArrayEquals(new double[] { 0.125, 0.125, 0.5 }, back[0], 1e-9);
		assertArrayEquals(new double[] { -10, -20, -5 }, back[1], 1e-9);
	}

	@Test(expected = IllegalArgumentException.class)
	public void testInvalidDownsampling() {
		CropMetadata.ofLevel(1, new double[] { 2, 0, 2 }).mappingTo(CropMetadata.ofLevel(0, new double[] { 1, 1, 1 }));
	}

	@Test
	public void testFootprintAreaScalesWithMapping() {
		final Img<UnsignedShortType> src = ArrayImgs.unsignedShorts(16, 16, 4);
		final FinalInterval target = ImgUtils.mapFootprint(src, new double[] { 0.25, 0.25, 0.5 }, new double[3]);
		assertEquals(4, target.dimension(0));
		assertEquals(2, target.dimension(2));
	}

	private static Img<FloatType> floats(final float... values) {
		final Img<FloatType> img = ArrayImgs.floats(values.length, 1, 1);
		final RandomAccess<FloatType> ra = img.randomAccess();
		for (int x = 0; x < values.length; x++) {
			ra.setPosition(new long[] { x, 0, 0 });
			ra.get().set(values[x]);
		}
		return img;
	}

	private static float[] floatRow(final Img<FloatType> img) {
		final float[] row = new float[(int) img.dimension(0)];
		final RandomAccess<FloatType> ra = img.randomAccess();
		for (int x = 0; x < row.length; x++) {
			ra.setPosition(new long[] { x, 0, 0 });
			row[x] = ra.get().get();
		}
		return row;
	}

	@Test
	public void testIntensityUpscaleIsLinear() {
		final Img<FloatType> src = floats(0, 10);
		final double[] a = { 2, 1, 1 };
		final double[] b = { 0, 0, 0 };
		final Img<FloatType> out = ImgUtils.rescaleIntensity(src, a, b, ImgUtils.mapFootprint(src, a, b));
		// Voxel centers of the target are at 0.25, 0.75, 1.25 and 1.75 (in source voxels): the borders are extended
		assertArrayEquals(new float[] { 0, 2.5f, 7.5f, 10 }, floatRow(out), 1e-5f);
	}

	@Test
	public void testIntensityDownscaleIsMean() {
		final Img<FloatType> src = floats(1, 3, 5, 9);
		final double[] a = { 0.5, 1, 1 };
		final double[] b = { 0, 0, 0 };
		final Img<FloatType> out = ImgUtils.rescaleIntensity(src, a, b, ImgUtils.mapFootprint(src, a, b));
		assertArrayEquals(new float[] { 2, 7 }, floatRow(out), 1e-5f);
	}

	@Test
	public void testIntensityConstantImageStaysConstant() {
		final Img<FloatType> src = floats(4, 4, 4);
		final double[] a = { 3, 1, 1 };
		final double[] b = { 0, 0, 0 };
		final Img<FloatType> out = ImgUtils.rescaleIntensity(src, a, b, ImgUtils.mapFootprint(src, a, b));
		assertArrayEquals(new float[] { 4, 4, 4, 4, 4, 4, 4, 4, 4 }, floatRow(out), 1e-5f);
	}

	@Test
	public void testIntensityTargetOutsideTheSourceIsBackground() {
		final Img<FloatType> src = floats(5, 5);
		final double[] a = { 1, 1, 1 };
		final double[] b = { 0, 0, 0 };
		final FinalInterval target = new FinalInterval(new long[] { -1, 0, 0 }, new long[] { 2, 0, 0 });
		assertArrayEquals(new float[] { 0, 5, 5, 0 }, floatRow(ImgUtils.rescaleIntensity(src, a, b, target)), 1e-5f);
	}
}
