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

package sc.fiji.snt.tracing.auto;

import ij.ImagePlus;
import net.imagej.ImgPlus;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.type.numeric.RealType;
import sc.fiji.snt.tracing.auto.gwdt.DiskBackedStorageBackend;
import sc.fiji.snt.tracing.auto.gwdt.StorageBackend;
import sc.fiji.snt.util.ImgUtils;

/**
 * Disk-backed GWDT tracer for very large images.
 * <p>
 * Keeps GWDT and Fast Marching data in disk-cached cell images (64x64x64 cells,
 * LRU cache of up to 1000 cells per image). Temporary files are created in SNT's
 * cache directory and deleted when tracing finishes.
 * </p>
 * Trade-offs:
 * <ul>
 *   <li>Memory: bounded cell cache, up to ~6 GiB when full (1000 cells x 64^3
 *   voxels x 25 bytes, see {@link DiskBackedStorageBackend#estimateMemoryUsage()}),
 *   independent of image size. Not included: the source image, the Fast Marching
 *   frontier, and the set of ALIVE voxel indices, which is kept on the heap and
 *   grows with the traced region</li>
 *   <li>Speed: 2-5x slower than {@link GWDTTracer} due to disk I/O</li>
 *   <li>Disk: up to ~25 bytes per voxel of temporary storage, e.g., ~2.4 GiB for
 *   a 1024x1024x100 image and ~390 GiB for a 4096x4096x1000 image</li>
 *   <li>Best for: Images whose working set (25 bytes per voxel) exceeds the
 *   available heap, provided enough scratch disk is available</li>
 * </ul>
 *
 * @param <T> pixel type
 * @author Tiago Ferreira
 * @see AbstractGWDTTracer
 * @see GWDTTracer
 */
public class DiskBackedGWDTTracer<T extends RealType<T>> extends AbstractGWDTTracer<T> {

    /**
     * Creates a new DiskBackedGWDTTracer.
     *
     * @param source  the grayscale image to trace
     * @param spacing voxel dimensions [x, y, z] in physical units
     */
    public DiskBackedGWDTTracer(final RandomAccessibleInterval<T> source, final double[] spacing) {
        super(source, spacing);
    }

    /**
     * Creates a new DiskBackedGWDTTracer from an ImgPlus.
     *
     * @param source the grayscale image to trace
     */
    public DiskBackedGWDTTracer(final ImgPlus<T> source) {
        this(source, ImgUtils.getSpacing(source));
    }

    /**
     * Creates a new DiskBackedGWDTTracer with isotropic spacing (1.0 for each dimension).
     */
    public DiskBackedGWDTTracer(final RandomAccessibleInterval<T> source) {
        this(source, createIsotropicSpacing(source.numDimensions()));
    }

    /**
     * Creates a new DiskBackedGWDTTracer from an ImagePlus.
     *
     * @param source the grayscale image to trace
     */
    public DiskBackedGWDTTracer(final ImagePlus source) {
        this(ImgUtils.getCtSlice(source), getSpacing(source, source.getNSlices() > 1 ? 3 : 2));
    }

    @Override
    protected StorageBackend createStorageBackend() {
        return new DiskBackedStorageBackend(dims);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static DiskBackedGWDTTracer<?> create(final ImgPlus<?> source) {
        return new DiskBackedGWDTTracer(source);
    }

    @SuppressWarnings({"rawtypes"})
    public static DiskBackedGWDTTracer<?> create(final ImagePlus source) {
        return new DiskBackedGWDTTracer(source);
    }


}
