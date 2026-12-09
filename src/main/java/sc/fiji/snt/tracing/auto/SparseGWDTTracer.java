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
import sc.fiji.snt.tracing.auto.gwdt.SparseStorageBackend;
import sc.fiji.snt.tracing.auto.gwdt.StorageBackend;
import sc.fiji.snt.util.ImgUtils;

/**
 * Sparse GWDT tracer using hash map storage.
 * <p>
 * Stores only values that differ from the defaults (unreached/FAR) in fastutil
 * open hash maps. Each stored entry costs roughly 20-40 bytes per map (8-byte key
 * plus value, at a 0.75 maximum load factor), versus a flat 25 bytes per voxel
 * for {@link GWDTTracer}. Memory therefore tracks the number of stored entries,
 * not the foreground fraction: background voxels (intensity at or below the
 * threshold) are stored as zero-distance entries during the GWDT pass, so
 * savings over {@link GWDTTracer} are only expected when the stored entries are
 * a small fraction of the voxels. Savings have not been benchmarked.
 * </p>
 * Trade-offs:
 * <ul>
 *   <li>Memory: depends on the number of stored entries, see above</li>
 *   <li>Speed: ~1.5-2x slower than {@link GWDTTracer} due to hash lookups</li>
 *   <li>Best for: Images with large, uniformly unreached regions</li>
 * </ul>
 * Unlike {@link DiskBackedGWDTTracer}, all data stays on the heap: there is no
 * upper bound on memory.
 *
 * @param <T> pixel type
 * @author Tiago Ferreira
 * @see AbstractGWDTTracer
 * @see GWDTTracer
 */
public class SparseGWDTTracer<T extends RealType<T>> extends AbstractGWDTTracer<T> {

    /**
     * Creates a new SparseGWDTTracer.
     *
     * @param source  the grayscale image to trace
     * @param spacing voxel dimensions [x, y, z] in physical units
     */
    public SparseGWDTTracer(final RandomAccessibleInterval<T> source, final double[] spacing) {
        super(source, spacing);
    }

    /**
     * Creates a new SparseGWDTTracer from an ImgPlus.
     *
     * @param source the grayscale image to trace
     */
    public SparseGWDTTracer(final ImgPlus<T> source) {
        this(source, ImgUtils.getSpacing(source));
    }

    /**
     * Creates a new SparseGWDTTracer with isotropic spacing (1.0 for each dimension).
     */
    public SparseGWDTTracer(final RandomAccessibleInterval<T> source) {
        this(source, createIsotropicSpacing(source.numDimensions()));
    }

    /**
     * Creates a new SparseGWDTTracer from an ImagePlus.
     *
     * @param source the grayscale image to trace
     */
    public SparseGWDTTracer(final ImagePlus source) {
        this(ImgUtils.getCtSlice(source), getSpacing(source, source.getNSlices() > 1 ? 3 : 2));
    }

    @Override
    protected StorageBackend createStorageBackend() {
        return new SparseStorageBackend(dims);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static SparseGWDTTracer<?> create(final ImgPlus<?> source) {
        return new SparseGWDTTracer(source);
    }

    @SuppressWarnings({"rawtypes"})
    public static SparseGWDTTracer<?> create(final ImagePlus source) {
        return new SparseGWDTTracer(source);
    }

}
