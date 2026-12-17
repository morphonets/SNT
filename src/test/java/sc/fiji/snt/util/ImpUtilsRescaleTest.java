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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

import ij.ImagePlus;
import ij.ImageStack;
import ij.process.FloatProcessor;
import ij.process.ShortProcessor;
import sc.fiji.snt.util.ImgUtils.LabelReduction;
import sc.fiji.snt.util.ImpUtils.CropMetadata;

/**
 * Tests for the {@link ImagePlus} variants of {@link ImpUtils#rescaleLabels} and {@link ImpUtils#rescaleIntensity}
 */
public class ImpUtilsRescaleTest {

	private static final double[] ONE = { 1, 1, 1 };
	private static final double[] TWO = { 2, 2, 2 };

	private static ImagePlus shorts(final int w, final int h, final int d, final int value, final double spacing) {
		final ImageStack stack = new ImageStack(w, h);
		for (int z = 0; z < d; z++) {
			final ShortProcessor sp = new ShortProcessor(w, h);
			sp.setValue(value);
			sp.fill();
			stack.addSlice(sp);
		}
		final ImagePlus imp = new ImagePlus("test", stack);
		imp.getCalibration().pixelWidth = spacing;
		imp.getCalibration().pixelHeight = spacing;
		imp.getCalibration().pixelDepth = spacing;
		return imp;
	}

	@Test
	public void testLabelsUpscaleCalibrationAndTag() {
		final ImagePlus imp = shorts(8, 8, 4, 7, 2);
		imp.getStack().getProcessor(3).set(1, 1, 9);
		final ImagePlus out = ImpUtils.rescaleLabels(imp, CropMetadata.ofLevel(1, TWO), CropMetadata.ofLevel(0, ONE),
				LabelReduction.MAJORITY);
		assertEquals(16, out.getWidth());
		assertEquals(16, out.getHeight());
		assertEquals(8, out.getNSlices());
		assertEquals(1d, out.getCalibration().pixelWidth, 1e-9);
		assertEquals(1d, out.getCalibration().pixelDepth, 1e-9);
		// Voxel (1, 1, slice 3 -> z = 2) of the source covers (2..3, 2..3, 4..5) of the result
		assertEquals(9, out.getStack().getProcessor(5).get(3, 3));
		assertEquals(7, out.getStack().getProcessor(5).get(4, 4));
		final CropMetadata meta = ImpUtils.getCropMetadata(out);
		assertNotNull(meta);
		assertEquals(0, meta.level());
	}

	@Test
	public void testIntensityDownscaleIsMean() {
		final ImagePlus imp = shorts(8, 8, 4, 10, 1);
		final ImagePlus out = ImpUtils.rescaleIntensity(imp, CropMetadata.ofLevel(0, ONE), CropMetadata.ofLevel(1, TWO));
		assertEquals(4, out.getWidth());
		assertEquals(2, out.getNSlices());
		assertEquals(2d, out.getCalibration().pixelWidth, 1e-9);
		assertEquals(10, out.getStack().getProcessor(1).get(2, 2));
		assertEquals(1, ImpUtils.getCropMetadata(out).level());
	}

	@Test
	public void testSingleSliceImage() {
		final ImagePlus imp = shorts(4, 4, 1, 3, 2);
		final ImagePlus out = ImpUtils.rescaleLabels(imp, CropMetadata.ofLevel(1, TWO), CropMetadata.ofLevel(0, ONE),
				LabelReduction.FOREGROUND);
		assertEquals(8, out.getWidth());
		assertEquals(3, out.getStack().getProcessor(1).get(5, 5));
	}

	@Test
	public void testChannelFrameAndOriginAreKept() {
		final ImagePlus imp = shorts(4, 4, 2, 5, 2);
		final CropMetadata from = new CropMetadata(new long[] { 2, 0, 0 }, 2, 3, 1, TWO);
		final ImagePlus out = ImpUtils.rescaleLabels(imp, from, CropMetadata.ofLevel(0, ONE), LabelReduction.MAJORITY);
		final CropMetadata meta = ImpUtils.getCropMetadata(out);
		assertEquals(2, meta.channel());
		assertEquals(3, meta.frame());
		assertEquals(4L, meta.voxelMin()[0]);
		assertEquals(0L, meta.voxelMin()[1]);
	}

	@Test
	public void testNonIntegerFloatsAreNotLabels() {
		final FloatProcessor fp = new FloatProcessor(4, 4);
		fp.setf(1, 1, 0.5f);
		final ImagePlus imp = new ImagePlus("floats", fp);
		assertThrows(IllegalArgumentException.class, () -> ImpUtils.rescaleLabels(imp, CropMetadata.ofLevel(1, TWO),
				CropMetadata.ofLevel(0, ONE), LabelReduction.MAJORITY));
		// ...but can be scaled as intensities
		assertEquals(8, ImpUtils.rescaleIntensity(imp, CropMetadata.ofLevel(1, TWO), CropMetadata.ofLevel(0, ONE))
				.getWidth());
	}

	@Test
	public void testInvalidScale() {
		final ImagePlus imp = shorts(4, 4, 2, 1, 1);
		assertThrows(IllegalArgumentException.class, () -> ImpUtils.rescaleLabels(imp,
				CropMetadata.ofLevel(0, new double[] { 0, 1, 1 }), CropMetadata.ofLevel(0, ONE),
				LabelReduction.MAJORITY));
	}
}
