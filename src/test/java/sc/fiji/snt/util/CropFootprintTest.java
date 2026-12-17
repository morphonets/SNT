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

import org.junit.Test;

import sc.fiji.snt.util.ImpUtils.CropMetadata;

/**
 * Tests for {@link CropMetadata#footprintIn(long[], CropMetadata)}
 */
public class CropFootprintTest {

	private static final double[] ONE = { 1, 1, 1 };
	private static final double[] FOUR = { 4, 4, 2 };

	@Test
	public void levelToFullResolution() {
		final CropMetadata crop = new CropMetadata(new long[] { 10, 20, 5 }, 1, 1, 2, FOUR);
		final long[][] box = crop.footprintIn(new long[] { 8, 6, 3 }, CropMetadata.ofLevel(0, ONE));
		assertArrayEquals(new long[] { 40, 80, 10 }, box[0]);
		assertArrayEquals(new long[] { 71, 103, 15 }, box[1]);
	}

	@Test
	public void fullResolutionToLevel() {
		final CropMetadata crop = new CropMetadata(new long[] { 40, 80, 10 }, 1, 1);
		final long[][] box = crop.footprintIn(new long[] { 32, 24, 6 }, CropMetadata.ofLevel(2, FOUR));
		assertArrayEquals(new long[] { 10, 20, 5 }, box[0]);
		assertArrayEquals(new long[] { 17, 25, 7 }, box[1]);
	}

	@Test
	public void roundTrip() {
		final CropMetadata crop = new CropMetadata(new long[] { 3, 4, 2 }, 1, 1, 2, FOUR);
		final long[] size = { 5, 7, 4 };
		final long[][] up = crop.footprintIn(size, CropMetadata.ofLevel(0, ONE));
		final CropMetadata full = new CropMetadata(up[0], 1, 1);
		final long[] fullSize = new long[3];
		for (int d = 0; d < 3; d++)
			fullSize[d] = up[1][d] - up[0][d] + 1;
		final long[][] down = full.footprintIn(fullSize, CropMetadata.ofLevel(2, FOUR));
		assertArrayEquals(new long[] { 3, 4, 2 }, down[0]);
		assertArrayEquals(new long[] { 7, 10, 5 }, down[1]);
	}

	@Test
	public void partialCoverageIsIncluded() {
		// x 10..14 at full resolution spans 2.5..3.75 at level 2: voxels 2 and 3
		final CropMetadata crop = new CropMetadata(new long[] { 10, 0, 0 }, 1, 1);
		final long[][] box = crop.footprintIn(new long[] { 5, 4, 2 }, CropMetadata.ofLevel(2, FOUR));
		assertArrayEquals(new long[] { 2, 0, 0 }, box[0]);
		assertArrayEquals(new long[] { 3, 0, 0 }, box[1]);
	}
}
