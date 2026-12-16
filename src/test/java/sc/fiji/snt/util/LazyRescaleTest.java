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
import static org.junit.Assert.assertTrue;

import java.util.Random;

import org.junit.Test;

import bdv.util.RandomAccessibleIntervalMipmapSource;
import bdv.viewer.Source;
import ij.ImagePlus;
import ij.ImageStack;
import ij.process.ShortProcessor;
import mpicbg.spim.data.sequence.FinalVoxelDimensions;
import net.imglib2.FinalInterval;
import net.imglib2.Interval;
import net.imglib2.RandomAccess;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.img.cell.AbstractCellImg;
import net.imglib2.img.Img;
import net.imglib2.img.array.ArrayImgs;
import net.imglib2.realtransform.AffineTransform3D;
import net.imglib2.type.numeric.integer.UnsignedShortType;
import net.imglib2.type.numeric.real.FloatType;
import net.imglib2.view.Views;
import sc.fiji.snt.util.ImgUtils.LabelReduction;
import sc.fiji.snt.util.ImpUtils.CropMetadata;
import sc.fiji.snt.util.ImpUtils.ScaledView;

/**
 * Tests for the lazy variants of the label and intensity rescalers, and for sources built from them
 */
public class LazyRescaleTest {

	private static final double[] ONE = { 1, 1, 1 };
	private static final double[] FOUR = { 4, 4, 2 };

	private static Img<UnsignedShortType> randomLabels(final long[] dims, final int max, final long seed) {
		final Img<UnsignedShortType> img = ArrayImgs.unsignedShorts(dims);
		final Random rnd = new Random(seed);
		for (final UnsignedShortType t : img)
			t.set(rnd.nextInt(max + 1));
		return img;
	}

	private static void assertSame(final RandomAccessibleInterval<? extends net.imglib2.type.numeric.RealType<?>> a,
			final RandomAccessibleInterval<? extends net.imglib2.type.numeric.RealType<?>> b) {
		assertArrayEquals(a.minAsLongArray(), b.minAsLongArray());
		assertArrayEquals(a.maxAsLongArray(), b.maxAsLongArray());
		final var ca = Views.flatIterable(a).cursor();
		final var cb = Views.flatIterable(b).cursor();
		while (ca.hasNext())
			assertEquals(ca.next().getRealDouble(), cb.next().getRealDouble(), 0);
	}

	@Test
	public void labelViewEqualsEagerUpscaling() {
		// A level 2 crop mapped to level 0: 160 x 120 x 20 voxels, i.e., several cells
		final Img<UnsignedShortType> labels = randomLabels(new long[] { 40, 30, 10 }, 6, 1);
		final CropMetadata from = new CropMetadata(new long[] { 3, 2, 1 }, 1, 1, 2, FOUR);
		final double[][] ab = from.mappingTo(CropMetadata.ofLevel(0, ONE));
		final FinalInterval target = ImgUtils.mapFootprint(labels, ab[0], ab[1]);
		for (final LabelReduction r : LabelReduction.values()) {
			final Img<UnsignedShortType> view = ImgUtils.rescaleLabelsView(labels, ab[0], ab[1], target, r);
			assertTrue(view instanceof AbstractCellImg);
			assertSame(ImgUtils.rescaleLabels(labels, ab[0], ab[1], target, r), view);
		}
	}

	@Test
	public void labelViewEqualsEagerDownscaling() {
		// A crop of level 0 mapped to level 2 (non-aligned crop, so that blocks are partial)
		final Img<UnsignedShortType> labels = randomLabels(new long[] { 150, 110, 21 }, 3, 2);
		final CropMetadata from = new CropMetadata(new long[] { 5, 7, 3 }, 1, 1);
		final double[][] ab = from.mappingTo(CropMetadata.ofLevel(2, FOUR));
		final FinalInterval target = ImgUtils.mapFootprint(labels, ab[0], ab[1]);
		for (final LabelReduction r : LabelReduction.values()) {
			assertSame(ImgUtils.rescaleLabels(labels, ab[0], ab[1], target, r),
					ImgUtils.rescaleLabelsView(labels, ab[0], ab[1], target, r));
		}
	}

	@Test
	public void intensityViewEqualsEager() {
		final Img<FloatType> img = ArrayImgs.floats(40, 30, 10);
		final Random rnd = new Random(3);
		for (final FloatType t : img)
			t.set(rnd.nextFloat());
		final CropMetadata from = new CropMetadata(new long[] { 1, 2, 3 }, 1, 1, 2, FOUR);
		for (final int level : new int[] { 0, 1, 2 }) {
			final double[] f = (level == 0) ? ONE : (level == 1) ? new double[] { 2, 2, 1 } : FOUR;
			final double[][] ab = from.mappingTo(CropMetadata.ofLevel(level, f));
			final FinalInterval target = ImgUtils.mapFootprint(img, ab[0], ab[1]);
			assertSame(ImgUtils.rescaleIntensity(img, ab[0], ab[1], target),
					ImgUtils.rescaleIntensityView(img, ab[0], ab[1], target));
		}
	}

	@Test
	public void subRegionOfViewEqualsWindowOfFullResult() {
		final Img<UnsignedShortType> labels = randomLabels(new long[] { 40, 30, 10 }, 6, 4);
		final CropMetadata from = new CropMetadata(new long[] { 3, 2, 1 }, 1, 1, 2, FOUR);
		final double[][] ab = from.mappingTo(CropMetadata.ofLevel(0, ONE));
		final FinalInterval full = ImgUtils.mapFootprint(labels, ab[0], ab[1]);
		final Interval window = new FinalInterval(new long[] { full.min(0) + 50, full.min(1) + 7, full.min(2) + 3 },
				new long[] { full.min(0) + 130, full.min(1) + 90, full.min(2) + 15 });
		final Img<UnsignedShortType> whole = ImgUtils.rescaleLabels(labels, ab[0], ab[1], full,
				LabelReduction.FOREGROUND);
		final Img<UnsignedShortType> part = ImgUtils.rescaleLabelsView(labels, ab[0], ab[1], window,
				LabelReduction.FOREGROUND);
		assertSame(Views.zeroMin(Views.interval(Views.translate(whole, full.minAsLongArray()), window)), part);
	}

	private static ImagePlus labelImage(final int w, final int h, final int d, final CropMetadata tag) {
		final ImageStack stack = new ImageStack(w, h);
		final Random rnd = new Random(5);
		for (int z = 0; z < d; z++) {
			final ShortProcessor sp = new ShortProcessor(w, h);
			for (int i = 0; i < w * h; i++)
				sp.set(i, 1 + rnd.nextInt(9));
			stack.addSlice(sp);
		}
		final ImagePlus imp = new ImagePlus("labels", stack);
		ImpUtils.setCropMetadata(imp, tag.voxelMin(), tag.channel(), tag.frame(), tag.level(), tag.downsampling());
		return imp;
	}

	@Test
	public void impViewMatchesEagerImageAndHoldsTag() {
		final CropMetadata tag = new CropMetadata(new long[] { 2, 3, 1 }, 1, 1, 2, FOUR);
		final ImagePlus imp = labelImage(8, 6, 4, tag);
		final CropMetadata to = CropMetadata.ofLevel(0, ONE);
		final ImagePlus eager = ImpUtils.rescaleLabels(imp, tag, to, LabelReduction.FOREGROUND);
		final ScaledView<?> view = ImpUtils.rescaleLabelsView(imp, tag, to, LabelReduction.FOREGROUND, null);
		assertArrayEquals(ImpUtils.getCropMetadata(eager).voxelMin(), view.tag().voxelMin());
		assertEquals(0, view.tag().level());
		assertArrayEquals(new long[] { 8, 12, 2 }, view.tag().voxelMin());
		assertArrayEquals(new long[] { 32, 24, 8 }, view.view().dimensionsAsLongArray());
		final RandomAccess<?> ra = view.view().randomAccess();
		for (int z = 0; z < 8; z++)
			for (int y = 0; y < 24; y++)
				for (int x = 0; x < 32; x++) {
					ra.setPosition(new long[] { x, y, z });
					assertEquals(eager.getStack().getVoxel(x, y, z),
							((net.imglib2.type.numeric.RealType<?>) ra.get()).getRealDouble(), 0);
				}
	}

	@Test
	public void impTargetRegionEqualsWindowOfFullResult() {
		final CropMetadata tag = new CropMetadata(new long[] { 2, 3, 1 }, 1, 1, 2, FOUR);
		final ImagePlus imp = labelImage(8, 6, 4, tag);
		final CropMetadata to = CropMetadata.ofLevel(0, ONE);
		final ImagePlus full = ImpUtils.rescaleLabels(imp, tag, to, LabelReduction.MAJORITY);
		final CropMetadata fullTag = ImpUtils.getCropMetadata(full);
		// A window in voxel indices of level 0
		final FinalInterval window = new FinalInterval(new long[] { 12, 16, 3 }, new long[] { 25, 30, 7 });
		final ImagePlus part = ImpUtils.rescaleLabels(imp, tag, to, LabelReduction.MAJORITY, window);
		assertArrayEquals(window.minAsLongArray(), ImpUtils.getCropMetadata(part).voxelMin());
		assertEquals(14, part.getWidth());
		assertEquals(15, part.getHeight());
		assertEquals(5, part.getNSlices());
		for (int z = 0; z < 5; z++)
			for (int y = 0; y < 15; y++)
				for (int x = 0; x < 14; x++)
					assertEquals(full.getStack().getVoxel(x + 12 - (int) fullTag.voxelMin()[0],
							y + 16 - (int) fullTag.voxelMin()[1], z + 3 - (int) fullTag.voxelMin()[2]),
							part.getStack().getVoxel(x, y, z), 0);
		assertEquals(14L * 15 * 5 * 2, ImpUtils.rescaledImageBytes(imp, tag, to, window));
	}

	// A source with 3 levels: 1x1x1, 2x2x1 and 4x4x2, anisotropic and offset in space
	@SuppressWarnings("unchecked")
	private static Source<UnsignedShortType> referenceSource() {
		final RandomAccessibleInterval<UnsignedShortType>[] levels = new RandomAccessibleInterval[] {
				ArrayImgs.unsignedShorts(64, 48, 16), ArrayImgs.unsignedShorts(32, 24, 16),
				ArrayImgs.unsignedShorts(16, 12, 8) };
		final double[][] scales = { { 1, 1, 1 }, { 2, 2, 1 }, { 4, 4, 2 } };
		final AffineTransform3D t = new AffineTransform3D();
		t.set(0.5, 0, 0);
		t.set(0.5, 1, 1);
		t.set(1.5, 2, 2);
		t.set(10, 0, 3);
		t.set(20, 1, 3);
		t.set(30, 2, 3);
		return new RandomAccessibleIntervalMipmapSource<>(levels, new UnsignedShortType(), scales,
				new FinalVoxelDimensions("um", 0.5, 0.5, 1.5), t, "reference");
	}

	@Test
	public void lazyLevelsAreRegisteredWithTheReference() {
		final Source<UnsignedShortType> ref = referenceSource();
		final CropMetadata tag = new CropMetadata(new long[] { 2, 3, 1 }, 1, 1, 2, FOUR);
		final ImagePlus imp = labelImage(8, 6, 4, tag);
		final Source<?> src = BigDataUtils.lazyLevelsSource(imp, ref, 0, true, LabelReduction.FOREGROUND);
		assertEquals(3, src.getNumMipmapLevels());
		final AffineTransform3D ref2 = new AffineTransform3D();
		ref.getSourceTransform(0, 2, ref2);
		final AffineTransform3D inv = ref2.inverse();
		final long[][] dims = { { 32, 24, 8 }, { 16, 12, 8 }, { 8, 6, 4 } };
		for (int l = 0; l < 3; l++) {
			final RandomAccessibleInterval<?> rai = src.getSource(0, l);
			assertArrayEquals(dims[l], rai.dimensionsAsLongArray());
			final AffineTransform3D t = new AffineTransform3D();
			src.getSourceTransform(0, l, t);
			final RandomAccess<?> ra = rai.randomAccess();
			final double[] voxel = new double[3];
			final double[] world = new double[3];
			final double[] local = new double[3];
			for (int z = 0; z < rai.dimension(2); z++)
				for (int y = 0; y < rai.dimension(1); y++)
					for (int x = 0; x < rai.dimension(0); x++) {
						voxel[0] = x;
						voxel[1] = y;
						voxel[2] = z;
						t.apply(voxel, world);
						inv.apply(world, local); // grid of level 2 of the reference
						// Voxel of the image: the reference grid, minus the position of the crop
						final int i = (int) Math.floor(local[0] + 0.5) - 2;
						final int j = (int) Math.floor(local[1] + 0.5) - 3;
						final int k = (int) Math.floor(local[2] + 0.5) - 1;
						ra.setPosition(new long[] { x, y, z });
						assertEquals(imp.getStack().getVoxel(i, j, k),
								((net.imglib2.type.numeric.RealType<?>) ra.get()).getRealDouble(), 0);
					}
		}
	}

	@Test
	public void labelsAreWrappedTo16Bits() {
		final Img<net.imglib2.type.numeric.real.FloatType> ids = ArrayImgs.floats(new float[] { 0, 1, 65535, 65536,
				131070, 131071, 70000, Float.NaN }, 8, 1, 1);
		final RandomAccessibleInterval<UnsignedShortType> view = ImgUtils.labelsToUnsignedShort(ids);
		final int[] expected = { 0, 1, 65535, 1, 65535, 1, 4465, 0 };
		final RandomAccess<UnsignedShortType> ra = view.randomAccess();
		for (int i = 0; i < expected.length; i++) {
			ra.setPosition(new long[] { i, 0, 0 });
			assertEquals(expected[i], ra.get().get());
		}
	}

	private static ImagePlus floatImage(final CropMetadata tag, final boolean withNaN) {
		final ImageStack stack = new ImageStack(8, 6);
		for (int z = 0; z < 4; z++) {
			final ij.process.FloatProcessor p = new ij.process.FloatProcessor(8, 6);
			for (int i = 0; i < 48; i++)
				p.setf(i, (withNaN && z == 0 && i == 0) ? Float.NaN : 70000f * (i % 3));
			stack.addSlice(p);
		}
		final ImagePlus imp = new ImagePlus("float", stack);
		ImpUtils.setCropMetadata(imp, tag.voxelMin(), 1, 1, tag.level(), tag.downsampling());
		return imp;
	}

	@Test
	public void floatImagesAreConvertedTo16BitSources() {
		final Source<UnsignedShortType> ref = referenceSource();
		final CropMetadata tag = new CropMetadata(new long[] { 2, 3, 1 }, 1, 1, 2, FOUR);
		final Source<?> labels = BigDataUtils.lazyLevelsSource(floatImage(tag, false), ref, 0, true,
				LabelReduction.FOREGROUND);
		assertTrue(labels.getType() instanceof UnsignedShortType);
		final Source<?> intensity = BigDataUtils.lazyLevelsSource(floatImage(tag, true), ref, 0, false,
				LabelReduction.FOREGROUND);
		assertTrue(intensity.getType() instanceof UnsignedShortType);
		final RandomAccess<?> ra = intensity.getSource(0, 2).randomAccess();
		ra.setPosition(new long[] { 2, 0, 1 }); // 70000 * 2: the maximum
		assertEquals(65535, ((UnsignedShortType) ra.get()).get());
		ra.setPosition(new long[] { 0, 0, 1 }); // 0: the minimum
		assertEquals(0, ((UnsignedShortType) ra.get()).get());
		ra.setPosition(new long[] { 0, 0, 0 }); // NaN
		assertEquals(0, ((UnsignedShortType) ra.get()).get());
		final RandomAccess<?> rl = labels.getSource(0, 2).randomAccess();
		rl.setPosition(new long[] { 1, 0, 1 }); // 70000: wraps around
		assertEquals(4465, ((UnsignedShortType) rl.get()).get());
	}

	@Test
	public void lazyLevelsRejectImagesOfAnotherSource() {
		final Source<UnsignedShortType> ref = referenceSource();
		// Claims to be level 2 with factors that this source does not have
		final CropMetadata tag = new CropMetadata(new long[3], 1, 1, 2, new double[] { 8, 8, 2 });
		final ImagePlus imp = labelImage(4, 4, 4, tag);
		try {
			BigDataUtils.lazyLevelsSource(imp, ref, 0, true, LabelReduction.FOREGROUND);
		} catch (final IllegalArgumentException expected) {
			return;
		}
		throw new AssertionError("Image of another source was accepted");
	}
}
