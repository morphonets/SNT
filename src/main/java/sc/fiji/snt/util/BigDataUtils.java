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

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import bdv.cache.SharedQueue;
import bdv.img.imaris.IHDF5Access;
import bdv.img.imaris.Imaris;
import bdv.img.imaris.ImarisImageLoader;
import bdv.spimdata.SpimDataMinimal;
import bdv.spimdata.XmlIoSpimDataMinimal;
import bdv.tools.brightness.ConverterSetup;
import bdv.util.BdvOptions;
import bdv.viewer.SourceAndConverter;
import mpicbg.spim.data.SpimDataException;
import mpicbg.spim.data.generic.AbstractSpimData;
import mpicbg.spim.data.sequence.FinalVoxelDimensions;
import mpicbg.spim.data.sequence.VoxelDimensions;
import net.imagej.ImgPlus;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.realtransform.AffineTransform3D;
import net.imglib2.type.numeric.NumericType;
import net.imglib2.view.Views;
import org.janelia.saalfeldlab.n5.N5Reader;
import org.janelia.saalfeldlab.n5.bdv.N5Viewer;
import org.janelia.saalfeldlab.n5.bdv.N5ViewerCreator;
import org.janelia.saalfeldlab.n5.ij.N5Importer;
import org.janelia.saalfeldlab.n5.ui.DataSelection;
import org.janelia.saalfeldlab.n5.universe.N5DatasetDiscoverer;
import org.janelia.saalfeldlab.n5.universe.N5Factory;
import org.janelia.saalfeldlab.n5.universe.N5TreeNode;
import org.janelia.saalfeldlab.n5.universe.metadata.N5Metadata;
import org.scijava.util.PlatformUtils;
import sc.fiji.snt.SNTUtils;
import software.amazon.awssdk.regions.Region;

/**
 * Utilities for opening and describing big data (out-of-core) datasets: N5 and OME-Zarr containers (local, HTTP(S) or
 * S3), BigDataViewer XML/HDF5 and Imaris files, and regular images, as {@link bdv.viewer.SourceAndConverter}s,
 * {@link AbstractSpimData} or {@link ImgPlus}. These are the sources displayed by {@link sc.fiji.snt.viewer.Bvv} and
 * {@link sc.fiji.snt.viewer.Bdv}, e.g., in SNT Stream.
 *
 * @author Tiago Ferreira
 */
public class BigDataUtils {

    /**
     * Overall wall-clock budget (seconds) for resolving a remote (S3/HTTPS) N5/Zarr container or image URL as per
     * {@link SNTUtils#runWithTimeout}. A bit more generous than {@link SNTUtils#openRemoteStream}'s per-connection
     * timeout, since discovery may involve several sequential requests (root/group metadata, per-dataset attributes,
     * etc.), not a single read.
     */
    private static final long NETWORK_TIMEOUT_SECONDS = 45;

    private BigDataUtils() {
        // static utility class
    }

    // -- Path resolution --

    /**
     * A single channel of a dataset at its highest resolution, as returned by {@link #openChannel}.
     *
     * @param img       the (lazy) full-resolution image of the channel
     * @param spacing   voxel size {@code {sx, sy, sz}} ({@code 1} if unknown)
     * @param unit      spatial unit, or {@code null} if unknown
     * @param name      channel name
     * @param nChannels number of channels in the dataset
     * @param origin    world position of voxel {@code (0, 0, 0)} {@code {ox, oy, oz}}
     */
    public record ChannelData(RandomAccessibleInterval<?> img, double[] spacing, String unit, String name,
                              int nChannels, double[] origin) {

        /** Creates a channel whose origin is at {@code (0, 0, 0)} */
        public ChannelData(final RandomAccessibleInterval<?> img, final double[] spacing, final String unit,
                           final String name, final int nChannels) {
            this(img, spacing, unit, name, nChannels, new double[]{0, 0, 0});
        }

        /**
         * Gets the (lazy) image as a calibrated, named {@link ImgPlus}, with spatial axes carrying the voxel size
         * and the origin, so that world coordinates (e.g., of markers) map to the right voxels
         *
         * @return the calibrated image, ready for SNT, BVV or {@link ImgUtils#crop}
         */
        public ImgPlus<?> toImgPlus() {
            final ImgPlus<?> imgPlus = ImgUtils.wrapWithSpacing(img, spacing, unit);
            for (int d = 0; d < Math.min(3, imgPlus.numDimensions()); d++) {
                final net.imagej.axis.AxisType type = imgPlus.axis(d).type();
                imgPlus.setAxis((unit == null || unit.isEmpty())
                        ? new net.imagej.axis.DefaultLinearAxis(type, spacing[d], origin[d])
                        : new net.imagej.axis.DefaultLinearAxis(type, unit, spacing[d], origin[d]), d);
            }
            imgPlus.setName(name);
            return imgPlus;
        }

        /**
         * Crops this channel to a box in world (calibrated) coordinates
         *
         * @param region {xMin, yMin, zMin, xMax, yMax, zMax} in world units (the corners can be in any order).
         *               Null for no cropping. The box is clamped to the bounds of the image
         * @return a channel (a view: no pixels are copied) whose origin is the world position of the first voxel
         * of the box, so that world coordinates computed from it are those of the full image
         * @throws IllegalArgumentException if the box is not 6-element, or does not intersect the image
         */
        public ChannelData crop(final double[] region) {
            if (region == null) return this;
            if (region.length != 6 || img.numDimensions() != 3)
                throw new IllegalArgumentException("Expected a 3D image and a region {xMin, yMin, zMin, xMax, yMax, "
                        + "zMax}");
            final long[] min = new long[3];
            final long[] max = new long[3];
            final double[] newOrigin = new double[3];
            for (int d = 0; d < 3; d++) {
                final long a = Math.round((Math.min(region[d], region[d + 3]) - origin[d]) / spacing[d]);
                final long b = Math.round((Math.max(region[d], region[d + 3]) - origin[d]) / spacing[d]);
                min[d] = img.min(d) + Math.max(0L, a);
                max[d] = Math.min(img.max(d), img.min(d) + b);
                if (max[d] < min[d])
                    throw new IllegalArgumentException("Region is outside the image along axis " + d
                            + ": image spans " + origin[d] + " to " + (origin[d] + (img.dimension(d) - 1) * spacing[d])
                            + " (calibrated units)");
                newOrigin[d] = origin[d] + (min[d] - img.min(d)) * spacing[d];
            }
            return new ChannelData(zeroMinInterval(img, min, max), spacing, unit, name, nChannels, newOrigin);
        }
    }

    private static <T> RandomAccessibleInterval<T> zeroMinInterval(final RandomAccessibleInterval<T> rai,
                                                                   final long[] min, final long[] max) {
        return Views.zeroMin(Views.interval(rai, min, max));
    }

    /**
     * A resolution level of a dataset, as returned by {@link #describe}.
     *
     * @param level   the level (0: full resolution)
     * @param dims    dimensions in voxels {@code {x, y, z}}
     * @param spacing voxel size {@code {sx, sy, sz}} at this level
     * @param origin  world position of voxel {@code (0, 0, 0)} at this level
     */
    public record LevelInfo(int level, long[] dims, double[] spacing, double[] origin) {}

    /**
     * Summary of a dataset, as returned by {@link #describe}.
     *
     * @param name        display name
     * @param nChannels   number of channels
     * @param nTimepoints number of timepoints
     * @param unit        spatial unit, or {@code null} if unknown
     * @param remote      whether the dataset is read over the network
     * @param chunkShape  chunk shape of the full resolution array {@code {x, y, z[, c, t]}}, or {@code null}
     * @param levels      the resolution levels, from full resolution to coarsest
     */
    public record DatasetInfo(String name, int nChannels, int nTimepoints, String unit, boolean remote,
                              int[] chunkShape, List<LevelInfo> levels) {
        /** @return the number of resolution levels */
        public int nLevels() {
            return levels.size();
        }

        @Override
        public String toString() {
            final StringBuilder sb = new StringBuilder(name).append(": ").append(nChannels).append(" channel(s), ")
                    .append(nTimepoints).append(" timepoint(s), ").append(remote ? "remote" : "local");
            if (chunkShape != null) sb.append(", chunks ").append(Arrays.toString(chunkShape));
            final String u = (unit == null) ? "" : " " + unit;
            for (final LevelInfo l : levels)
                sb.append("\n  level ").append(l.level()).append(": ").append(Arrays.toString(l.dims()))
                        .append(" voxels, spacing ").append(Arrays.toString(l.spacing())).append(u)
                        .append(", origin ").append(Arrays.toString(l.origin()));
            return sb.toString();
        }
    }

    /**
     * Opens one channel of a dataset at full resolution, whatever its format: BDV {@code .xml} or Imaris
     * {@code .ims} files (opened in memory, no XML sidecar is written), N5/OME-Zarr containers (local or remote),
     * or regular image files such as TIFF (see {@link ImgUtils#open(String)}).
     * Channels are in the order they are displayed by the viewers. Intended for scripts that operate on the full
     * volume (see {@code ChannelUnmixing.groovy}).
     *
     * @param path       path or URL of the dataset
     * @param channelIdx index of the channel (0-based)
     * @param timepoint  index of the timepoint (0-based)
     * @return the channel
     * @throws IOException              if the dataset cannot be opened
     * @throws IllegalArgumentException if the format is unsupported or the indices are out of range
     */
    public static ChannelData openChannel(final String path, final int channelIdx, final int timepoint)
            throws IOException {
        return openChannel(path, channelIdx, timepoint, 0);
    }

    /**
     * Opens one channel of a dataset at the specified resolution level. See
     * {@link #openChannel(String, int, int)}.
     *
     * @param path       path or URL of the dataset
     * @param channelIdx index of the channel (0-based)
     * @param timepoint  index of the timepoint (0-based)
     * @param level      resolution level (0: full resolution). See {@link #describe(String)}
     * @return the channel, with the voxel size of the requested level
     * @throws IOException              if the dataset cannot be opened
     * @throws IllegalArgumentException if the format is unsupported or the indices are out of range
     */
    public static ChannelData openChannel(final String path, final int channelIdx, final int timepoint,
                                          final int level) throws IOException {
        if (level < 0) throw new IllegalArgumentException("Invalid level: " + level);
        final String lower = path.toLowerCase(Locale.ROOT);
        try {
            if (lower.endsWith(".xml") || lower.endsWith(".ims")) {
                    final AbstractSpimData<?> sd = lockImarisReads(lower.endsWith(".ims") ? Imaris.openIms(path)
                        : loadXml(path));
                final var seq = sd.getSequenceDescription();
                final var setups = seq.getViewSetupsOrdered();
                if (channelIdx < 0 || channelIdx >= setups.size())
                    throw new IllegalArgumentException("Channel " + channelIdx + " not found: dataset has "
                            + setups.size() + " channel(s)");
                final var timepoints = seq.getTimePoints().getTimePointsOrdered();
                if (timepoint < 0 || timepoint >= timepoints.size())
                    throw new IllegalArgumentException("Timepoint " + timepoint + " not found: dataset has "
                            + timepoints.size() + " timepoint(s)");
                final var setup = setups.get(channelIdx);
                if (!(seq.getImgLoader() instanceof bdv.ViewerImgLoader loader))
                    throw new IllegalArgumentException("Unsupported image loader: " + seq.getImgLoader().getClass());
                final var setupLoader = loader.getSetupImgLoader(setup.getId());
                if (level >= setupLoader.numMipmapLevels())
                    throw new IllegalArgumentException("Level " + level + " not found: dataset has "
                            + setupLoader.numMipmapLevels() + " level(s)");
                final RandomAccessibleInterval<?> img = setupLoader
                        .getImage(timepoints.get(timepoint).getId(), level);
                final double[] spacing = {1, 1, 1};
                String unit = null;
                if (setup.hasVoxelSize()) {
                    final VoxelDimensions vd = setup.getVoxelSize();
                    for (int d = 0; d < 3; d++) spacing[d] = vd.dimension(d);
                    unit = vd.unit();
                }
                final double[] factors = setupLoader.getMipmapResolutions()[level];
                for (int d = 0; d < 3; d++) spacing[d] *= factors[d];
                final String name = (setup.getName() == null || setup.getName().isBlank())
                        ? "channel" + channelIdx : setup.getName();
                return new ChannelData(img, spacing, unit, name, setups.size());
            }
            if (isPlainImageFile(path, lower))
                return openImageFile(path, channelIdx, timepoint, level);
            final Object resolved = resolvePathToSource(path);
            if (!(resolved instanceof N5Sources n5))
                throw new IllegalArgumentException("Unsupported dataset (expected an image file, .xml, .ims, N5 "
                        + "or OME-Zarr container): " + path);
            if (channelIdx < 0 || channelIdx >= n5.sources().size())
                throw new IllegalArgumentException("Channel " + channelIdx + " not found: dataset has "
                        + n5.sources().size() + " channel(s)");
            if (timepoint < 0 || timepoint >= n5.numTimepoints())
                throw new IllegalArgumentException("Timepoint " + timepoint + " not found: dataset has "
                        + n5.numTimepoints() + " timepoint(s)");
            final bdv.viewer.Source<?> src = n5.sources().get(channelIdx).getSpimSource();
            if (level >= src.getNumMipmapLevels())
                throw new IllegalArgumentException("Level " + level + " not found: dataset has "
                        + src.getNumMipmapLevels() + " level(s)");
            final double[] spacing = levelSpacing(src, timepoint, level);
            final VoxelDimensions vd = src.getVoxelDimensions();
            final String unit = (vd == null) ? null : vd.unit();
            return new ChannelData(src.getSource(timepoint, level), spacing, unit, src.getName(),
                    n5.sources().size(), levelOrigin(src, timepoint, level));
        } catch (final SpimDataException e) {
            throw new IOException("Could not open '" + path + "': " + e.getMessage(), e);
        }
    }

    /** Whether path is a local file that is not a (single file) big data container */
    private static boolean isPlainImageFile(final String path, final String lowerCasePath) {
        if (isRemoteUrl(path)) return false;
        if (!new File(path).isFile()) return false;
        return !(lowerCasePath.contains(".n5") || lowerCasePath.contains(".zarr") || lowerCasePath.endsWith(".h5")
                || lowerCasePath.endsWith(".hdf5") || lowerCasePath.endsWith(".zip"));
    }

    /**
     * Opens one channel of a regular image file (e.g., TIFF) through {@link ImgUtils#open(String)}. Such files
     * have a single resolution level
     */
    private static ChannelData openImageFile(final String path, final int channelIdx, final int timepoint,
                                             final int level) throws IOException {
        if (level != 0)
            throw new IllegalArgumentException("Level " + level + " not found: image file has a single level");
        final ImgPlus<?> imgPlus = isLargeLocalFile(path) ? ImgUtils.openLazy(path) : ImgUtils.open(path);
        if (imgPlus == null) throw new IOException("Could not open '" + path + "'");
        final int cDim = imgPlus.dimensionIndex(net.imagej.axis.Axes.CHANNEL);
        final int tDim = imgPlus.dimensionIndex(net.imagej.axis.Axes.TIME);
        final int nC = (cDim < 0) ? 1 : (int) imgPlus.dimension(cDim);
        final int nT = (tDim < 0) ? 1 : (int) imgPlus.dimension(tDim);
        if (channelIdx < 0 || channelIdx >= nC)
            throw new IllegalArgumentException("Channel " + channelIdx + " not found: dataset has " + nC
                    + " channel(s)");
        if (timepoint < 0 || timepoint >= nT)
            throw new IllegalArgumentException("Timepoint " + timepoint + " not found: dataset has " + nT
                    + " timepoint(s)");
        RandomAccessibleInterval<?> img = imgPlus;
        // Slice the higher dimension first so that the lower index stays valid
        final int hi = Math.max(cDim, tDim);
        final int lo = Math.min(cDim, tDim);
        if (hi >= 0) img = hyperSlice(img, hi, (hi == cDim) ? channelIdx : timepoint);
        if (lo >= 0) img = hyperSlice(img, lo, (lo == cDim) ? channelIdx : timepoint);
        if (img.numDimensions() == 2) img = Views.addDimension(Views.zeroMin(img), 0, 0);
        if (img.numDimensions() != 3)
            throw new IllegalArgumentException("Expected a 2D/3D channel, but found " + img.numDimensions() + "D");
        final double[] spacing = {ImgUtils.getSpacing(imgPlus, net.imagej.axis.Axes.X),
                ImgUtils.getSpacing(imgPlus, net.imagej.axis.Axes.Y),
                ImgUtils.getSpacing(imgPlus, net.imagej.axis.Axes.Z)};
        final int xDim = imgPlus.dimensionIndex(net.imagej.axis.Axes.X);
        final String unit = (xDim < 0) ? null : imgPlus.axis(xDim).unit();
        final String base = (imgPlus.getName() == null || imgPlus.getName().isBlank()) ? new File(path).getName()
                : imgPlus.getName();
        return new ChannelData(Views.zeroMin(img), spacing, unit, (nC > 1) ? base + " C" + (channelIdx + 1) : base,
                nC);
    }

    private static <T> RandomAccessibleInterval<T> hyperSlice(final RandomAccessibleInterval<T> rai, final int d,
                                                              final long pos) {
        return Views.hyperSlice(rai, d, pos);
    }

    /**
     * Voxel size of a resolution level of a source: the voxel size of the full resolution level (if known)
     * scaled by the ratio of the level's to the full resolution level's transform scale, so that it is correct
     * regardless of whether the source transform already includes the calibration
     */
    private static double[] levelSpacing(final bdv.viewer.Source<?> src, final int timepoint, final int level) {
        final double[] spacing = {1, 1, 1};
        final VoxelDimensions vd = src.getVoxelDimensions();
        final double[] n0 = transformScale(src, timepoint, 0);
        final double[] nl = transformScale(src, timepoint, level);
        for (int d = 0; d < 3; d++) {
            final double base = (vd != null) ? vd.dimension(d) : n0[d];
            spacing[d] = (n0[d] > 0) ? base * nl[d] / n0[d] : base;
        }
        return spacing;
    }

    /**
     * A source of an image extracted from (a resolution level of) another source, e.g., labels computed on a coarse
     * crop, that has the same resolution levels as that source. The levels other than the native one of the image
     * are computed on demand (see {@link ImpUtils#rescaleLabelsView}), so that no pyramid, nor a full-size copy of
     * the image, is ever stored. The source can be added to a viewer like any other.
     *
     * @param imp       the image. Single channel and timepoint, and tagged with its position in {@code reference}
     *                  (see {@link ImpUtils#getCropMetadata(ij.ImagePlus)}). 8 and 16-bit images are used as they
     *                  are. Other images (32-bit) are converted lazily to 16 bits, as BVV renders unsigned 8 and
     *                  16-bit data only: label IDs wrap around above 65535 (see
     *                  {@link ImgUtils#labelsToUnsignedShort}) and intensities are rescaled from their range to
     *                  0-65535 (NaN becomes 0)
     * @param reference the source {@code imp} was extracted from (it defines the levels and the position in the scene)
     * @param timepoint the (0-based) timepoint of {@code reference} used to read the transforms of its levels
     * @param labels    true if the image holds labels (never interpolated), false for intensities
     * @param reduction the rule used for labels at levels coarser than the image
     * @return the source. Its name is the title of the image
     * @throws IllegalArgumentException if the image is not tagged, is not supported, or does not seem to come from
     *                                  {@code reference}
     */
    @SuppressWarnings({ "unchecked", "rawtypes" })
    public static bdv.viewer.Source<?> lazyLevelsSource(final ij.ImagePlus imp, final bdv.viewer.Source<?> reference,
            final int timepoint, final boolean labels, final ImgUtils.LabelReduction reduction) {
        final ImpUtils.CropMetadata tag = ImpUtils.getCropMetadata(imp);
        if (tag == null) throw new IllegalArgumentException("The image has no region metadata");
        if (imp.getNChannels() > 1 || imp.getNFrames() > 1 || imp.getBitDepth() == 24)
            throw new IllegalArgumentException("Only single-channel, single-timepoint, grayscale images are supported");
        if (labels && !ImpUtils.isIntegerValued(imp))
            throw new IllegalArgumentException("The image has non-integer values: it cannot hold labels");
        RandomAccessibleInterval base = ImgUtils.getCtSlice3d(imp, 1, 1);
        if (imp.getBitDepth() != 8 && imp.getBitDepth() != 16) {
            if (labels) {
                base = ImgUtils.labelsToUnsignedShort(base);
            } else {
                final ij.process.StackStatistics stats = new ij.process.StackStatistics(imp);
                base = ImgUtils.toUnsignedShortIfFloat(base, stats.min,
                        (stats.max > stats.min) ? stats.max : stats.min + 1);
            }
        }
        return lazyLevels(base, tag, reference, timepoint, labels, reduction, imp.getTitle());
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static <T extends net.imglib2.type.numeric.RealType<T> & net.imglib2.type.NativeType<T>> bdv.viewer.Source<T> lazyLevels(
            final RandomAccessibleInterval<T> base, final ImpUtils.CropMetadata tag, final bdv.viewer.Source<?> reference,
            final int timepoint, final boolean labels, final ImgUtils.LabelReduction reduction, final String name) {
        final int n = reference.getNumMipmapLevels();
        if (tag.level() >= n)
            throw new IllegalArgumentException("The image comes from level " + tag.level() + ", but the source has "
                    + n + " level(s)");
        final double[] scale0 = transformScale(reference, timepoint, 0);
        final List<RandomAccessibleInterval<T>> levels = new ArrayList<>();
        final List<AffineTransform3D> transforms = new ArrayList<>();
        for (int l = 0; l < n; l++) {
            final double[] scale = transformScale(reference, timepoint, l);
            final double[] factors = new double[3];
            for (int d = 0; d < 3; d++)
                factors[d] = scale[d] / scale0[d];
            if (l == tag.level()) {
                for (int d = 0; d < 3; d++)
                    if (Math.abs(factors[d] - tag.downsampling()[d]) > 1e-3 * factors[d])
                        throw new IllegalArgumentException("The image does not seem to come from the source "
                                + "(its resolution level differs)");
            }
            final ImpUtils.CropMetadata to = ImpUtils.CropMetadata.ofLevel(l, factors);
            final double[][] ab = tag.mappingTo(to);
            final net.imglib2.FinalInterval target = ImgUtils.mapFootprint(base, ab[0], ab[1]);
            levels.add(labels ? ImgUtils.rescaleLabelsView(base, ab[0], ab[1], target, reduction)
                    : ImgUtils.rescaleIntensityView(base, ab[0], ab[1], target));
            // Levels are zero-min: voxel 0 is the first voxel of the footprint
            final AffineTransform3D t = new AffineTransform3D();
            reference.getSourceTransform(timepoint, l, t);
            t.concatenate(new net.imglib2.realtransform.Translation3D(target.min(0), target.min(1), target.min(2)));
            transforms.add(t);
        }
        return new LazyLevelsSource<>(levels, transforms, base.getType().createVariable(),
                reference.getVoxelDimensions(), name, labels);
    }

    /** Source whose levels are given (typically lazy) images, each with its own transform */
    private static final class LazyLevelsSource<T extends net.imglib2.type.numeric.NumericType<T>>
            implements bdv.viewer.Source<T> {
        private final List<RandomAccessibleInterval<T>> levels;
        private final List<AffineTransform3D> transforms;
        private final T type;
        private final VoxelDimensions voxelDimensions;
        private final String name;
        private final boolean labels;

        LazyLevelsSource(final List<RandomAccessibleInterval<T>> levels, final List<AffineTransform3D> transforms,
                final T type, final VoxelDimensions voxelDimensions, final String name, final boolean labels) {
            this.levels = levels;
            this.transforms = transforms;
            this.type = type;
            this.voxelDimensions = voxelDimensions;
            this.name = name;
            this.labels = labels;
        }

        @Override
        public boolean isPresent(final int t) {
            return true;
        }

        @Override
        public RandomAccessibleInterval<T> getSource(final int t, final int level) {
            return levels.get(level);
        }

        @Override
        public net.imglib2.RealRandomAccessible<T> getInterpolatedSource(final int t, final int level,
                final bdv.viewer.Interpolation method) {
            final net.imglib2.RandomAccessible<T> extended = Views.extendZero(levels.get(level));
            return (method == bdv.viewer.Interpolation.NLINEAR && !labels)
                    ? Views.interpolate(extended,
                            new net.imglib2.interpolation.randomaccess.ClampingNLinearInterpolatorFactory<>())
                    : Views.interpolate(extended,
                            new net.imglib2.interpolation.randomaccess.NearestNeighborInterpolatorFactory<>());
        }

        @Override
        public void getSourceTransform(final int t, final int level, final AffineTransform3D transform) {
            transform.set(transforms.get(level));
        }

        @Override
        public T getType() {
            return type;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public VoxelDimensions getVoxelDimensions() {
            return voxelDimensions;
        }

        @Override
        public int getNumMipmapLevels() {
            return levels.size();
        }
    }

    /**
     * Scale of the transform of a resolution level of a source, per axis: the length of each column of the
     * source-to-world matrix (rotation/shear independent).
     *
     * @param src       the source
     * @param timepoint the timepoint (0-based)
     * @param level     the resolution level (0 is full resolution)
     * @return the scale of {x, y, z}, in world units per voxel
     */
    public static double[] transformScale(final bdv.viewer.Source<?> src, final int timepoint, final int level) {
        final AffineTransform3D t = new AffineTransform3D();
        src.getSourceTransform(timepoint, level, t);
        final double[] scale = new double[3];
        for (int d = 0; d < 3; d++)
            scale[d] = Math.sqrt(t.get(0, d) * t.get(0, d) + t.get(1, d) * t.get(1, d) + t.get(2, d) * t.get(2, d));
        return scale;
    }

    /** World position of voxel (0, 0, 0) of a resolution level of a source */
    public static double[] levelOrigin(final bdv.viewer.Source<?> src, final int timepoint, final int level) {
        final AffineTransform3D t = new AffineTransform3D();
        src.getSourceTransform(timepoint, level, t);
        return new double[]{t.get(0, 3), t.get(1, 3), t.get(2, 3)};
    }

    /**
     * Describes a dataset without reading its pixels: channels, timepoints, chunking and the dimensions and
     * voxel size of each resolution level. Supports N5/OME-Zarr containers (local or remote), Imaris (.ims) and
     * BDV XML datasets, and single-level images (reported as one level).
     *
     * @param path path or URL of the dataset
     * @return the dataset summary
     * @throws IllegalArgumentException if the dataset cannot be opened or its format is not supported
     */
    public static DatasetInfo describe(final String path) {
        final String lowerPath = path.toLowerCase(Locale.ROOT);
        if (lowerPath.endsWith(".ims") || lowerPath.endsWith(".xml")) return describeSpimData(path, lowerPath);
        final Object resolved = resolvePathToSource(path);
        if (resolved instanceof N5Sources(
                List<SourceAndConverter<?>> sources, int numTimepoints, String name, int[] chunkShape, boolean remote
        )) {
            if (sources.isEmpty()) throw new IllegalArgumentException("No sources found in: " + path);
            final bdv.viewer.Source<?> src = sources.getFirst().getSpimSource();
            final VoxelDimensions vd = src.getVoxelDimensions();
            final List<LevelInfo> levels = new ArrayList<>();
            for (int l = 0; l < src.getNumMipmapLevels(); l++)
                levels.add(new LevelInfo(l, src.getSource(0, l).dimensionsAsLongArray(), levelSpacing(src, 0, l),
                        levelOrigin(src, 0, l)));
            return new DatasetInfo(name, sources.size(), numTimepoints,
                    (vd == null) ? null : vd.unit(), remote, chunkShape, levels);
        }
        if (resolved instanceof final ImgPlus<?> img) {
            final double[] spacing = {1, 1, 1};
            for (int d = 0; d < Math.min(3, img.numDimensions()); d++) spacing[d] = img.averageScale(d);
            final long[] dims = new long[3];
            Arrays.fill(dims, 1);
            for (int d = 0; d < Math.min(3, img.numDimensions()); d++) dims[d] = img.dimension(d);
            final int cIdx = img.dimensionIndex(net.imagej.axis.Axes.CHANNEL);
            final int tIdx = img.dimensionIndex(net.imagej.axis.Axes.TIME);
            final String unit = (img.numDimensions() > 0) ? img.axis(0).unit() : null;
            return new DatasetInfo(img.getName(), (cIdx < 0) ? 1 : (int) img.dimension(cIdx),
                    (tIdx < 0) ? 1 : (int) img.dimension(tIdx), unit, isRemoteUrl(path), null,
                    List.of(new LevelInfo(0, dims, spacing, ImgUtils.getOrigins(img))));
        }
        throw new IllegalArgumentException("describe() does not support this format: " + path);
    }

    /**
     * Compares two calibration values.
     *
     * @return true if the values differ by no more than 0.1% of the largest one
     */
    public static boolean similar(final double a, final double b) {
        return Math.abs(a - b) <= 1e-3 * Math.max(Math.abs(a), Math.abs(b));
    }

    /**
     * @param source an {@link AbstractSpimData} or {@link N5Sources} instance (see {@link #resolvePathToSource(String)})
     * @return the number of sources (channels/setups) that displaying it would add, or 0 if unsupported
     */
    public static int countSources(final Object source) {
        if (source instanceof N5Sources n5) return n5.sources().size();
        if (source instanceof AbstractSpimData<?> sd) return sd.getSequenceDescription().getViewSetupsOrdered().size();
        return 0;
    }

    /**
     * The geometry of a dataset's first source, at full resolution.
     *
     * @param dims   size in voxels (x, y, z)
     * @param voxel  voxel size (x, y, z), or null if unknown
     * @param origin translation of the source transform (x, y, z), or null if unknown/not applicable. Only read from
     *               {@link N5Sources}, as {@code BigDataLoaderCmd} does
     */
    public record Geometry(long[] dims, double[] voxel, double[] origin) {

        /**
         * Compares this geometry with a reference (e.g., that of an SNT session).
         *
         * @return a description of the first difference, or null if the geometries are compatible
         */
        public String mismatch(final int[] refDims, final double[] refVoxel, final double[] refOrigin) {
            for (int d = 0; d < 3; d++) {
                if (dims[d] != refDims[d]) return "dimensions (" + dims[0] + "x" + dims[1] + "x" + dims[2]
                        + ") differ from the current dataset (" + refDims[0] + "x" + refDims[1] + "x" + refDims[2] + ")";
            }
            if (voxel == null) return "its voxel size is unknown";
            for (int d = 0; d < 3; d++) {
                if (!similar(voxel[d], refVoxel[d]))
                    return String.format("voxel size (%.4f, %.4f, %.4f) differs from the current dataset "
                            + "(%.4f, %.4f, %.4f)", voxel[0], voxel[1], voxel[2], refVoxel[0], refVoxel[1], refVoxel[2]);
            }
            if (origin != null) {
                final double tol = 1e-3 * Math.max(refVoxel[0], Math.max(refVoxel[1], refVoxel[2]));
                for (int d = 0; d < 3; d++) {
                    if (Math.abs(origin[d] - refOrigin[d]) > tol) return "its origin differs from the current dataset";
                }
            }
            return null;
        }
    }

    /**
     * @param source an {@link AbstractSpimData} or {@link N5Sources} instance (see {@link #resolvePathToSource(String)})
     * @return the geometry of its first source, or null if it could not be determined
     */
    public static Geometry geometryOf(final Object source) {
        if (source instanceof N5Sources n5 && !n5.sources().isEmpty()) {
            final var src = n5.sources().getFirst().getSpimSource();
            final var itvl = src.getSource(0, 0);
            final var vd = src.getVoxelDimensions();
            final AffineTransform3D t = new AffineTransform3D();
            src.getSourceTransform(0, 0, t);
            return new Geometry(new long[] { itvl.dimension(0), itvl.dimension(1), itvl.dimension(2) },
                    (vd == null) ? null : new double[] { vd.dimension(0), vd.dimension(1), vd.dimension(2) },
                    new double[] { t.get(0, 3), t.get(1, 3), t.get(2, 3) });
        }
        if (source instanceof AbstractSpimData<?> sd && !sd.getSequenceDescription().getViewSetupsOrdered().isEmpty()) {
            final var setup = sd.getSequenceDescription().getViewSetupsOrdered().getFirst();
            if (!setup.hasSize()) return null;
            return new Geometry(new long[] { setup.getSize().dimension(0), setup.getSize().dimension(1),
                    setup.getSize().dimension(2) }, !setup.hasVoxelSize() ? null
                    : new double[] { setup.getVoxelSize().dimension(0), setup.getVoxelSize().dimension(1),
                    setup.getVoxelSize().dimension(2) }, null);
        }
        return null;
    }

    /**
     * Checks whether a file is a BigDataViewer dataset descriptor (i.e., its root element is {@code SpimData}). Only
     * the first few KB of the file are read, so this is safe to call on large files. Does not validate the dataset
     *
     * @param file the file to be checked
     * @return true if the file looks like a BDV XML dataset
     */
    public static boolean isSpimDataXml(final File file) {
        if (file == null || IOUtils.getType(file) != IOUtils.FileType.XML) return false;
        try (java.io.InputStream in = java.nio.file.Files.newInputStream(file.toPath())) {
            final String head = new String(in.readNBytes(4096), java.nio.charset.StandardCharsets.ISO_8859_1);
            return head.contains("<SpimData");
        } catch (final java.io.IOException | RuntimeException ex) {
            return false;
        }
    }

    // Same access as openChannel(): .ims files are opened in memory (no XML sidecar is written next to them)
    private static DatasetInfo describeSpimData(final String path, final String lowerPath) {
        try {
            final AbstractSpimData<?> sd = lockImarisReads(
                    lowerPath.endsWith(".ims") ? Imaris.openIms(path) : loadXml(path));
            final var seq = sd.getSequenceDescription();
            final var setups = seq.getViewSetupsOrdered();
            if (setups.isEmpty()) throw new IllegalArgumentException("No channels found in: " + path);
            final var timepoints = seq.getTimePoints().getTimePointsOrdered();
            if (!(seq.getImgLoader() instanceof bdv.ViewerImgLoader loader))
                throw new IllegalArgumentException("Unsupported image loader: " + seq.getImgLoader().getClass());
            final var setup = setups.getFirst();
            final var setupLoader = loader.getSetupImgLoader(setup.getId());
            final double[] voxel = {1, 1, 1};
            String unit = null;
            if (setup.hasVoxelSize()) {
                for (int d = 0; d < 3; d++) voxel[d] = setup.getVoxelSize().dimension(d);
                unit = setup.getVoxelSize().unit();
            }
            final double[][] factors = setupLoader.getMipmapResolutions();
            final List<LevelInfo> levels = new ArrayList<>();
            for (int l = 0; l < setupLoader.numMipmapLevels(); l++) {
                final long[] dims = setupLoader.getImage(timepoints.getFirst().getId(), l).dimensionsAsLongArray();
                final double[] spacing = new double[3];
                for (int d = 0; d < 3; d++) spacing[d] = voxel[d] * factors[l][d];
                levels.add(new LevelInfo(l, Arrays.copyOf(dims, 3), spacing, new double[]{0, 0, 0}));
            }
            return new DatasetInfo(new File(path).getName(), setups.size(), timepoints.size(), unit, false, null,
                    levels);
        } catch (final IOException | SpimDataException e) {
            throw new IllegalArgumentException("Could not open " + path + ": " + rootMessage(e), e);
        }
    }

    /**
     * Resolves a file path to an {@link AbstractSpimData} (for {@code .ims} and
     * {@code .xml} files), an {@link N5Sources} (for {@code .n5}/{@code .zarr}
     * containers), or an {@link ImgPlus} (fallback).
     *
     * @param filePathOrUrl path or URL to the image file
     * @return an {@link AbstractSpimData}, {@link N5Sources}, or {@link ImgPlus}
     * @throws IllegalArgumentException if the file cannot be opened
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static Object resolvePathToSource(final String filePathOrUrl) {
        final Object source = resolveRawPathToSource(filePathOrUrl);
        // Single choke point: every ImgPlus handed to SNT, BVV and BDV has X, Y, Z leading, then optional C, T
        return (source instanceof ImgPlus<?> img) ? ImgUtils.normalizeToXYZ((ImgPlus) img) : source;
    }

    private static Object resolveRawPathToSource(final String filePathOrUrl) {
        // Remote containers (e.g. https://.../dataset.ome.zarr, s3://bucket/key) have no meaningful
        // java.io.File representation: File#getAbsolutePath() would mangle the URL by prepending the
        // current working directory, since "https:" etc. isn't a recognized absolute-path prefix. Route
        // these straight to the N5/Zarr reader (which already knows how to read directly from URLs, including
        // public S3-hosted OME-Zarr datasets) before any File-based logic gets a chance to corrupt the string
        if (isRemoteUrl(filePathOrUrl)) {
            final String url = restoreUrlScheme(filePathOrUrl);
            // NB: N5/Zarr discovery goes through third-party readers (n5-universe/n5-viewer_fiji) with no timeout knob.
            // A stalled/unreachable remote host call can hang indefinitely, including downstream EDT calls (e.g., BDV/
            // BVV's own show()/render init)
            try {
                return SNTUtils.runWithTimeout(() -> resolveN5ToSources(url, displayNameFromUrl(url)),
                        NETWORK_TIMEOUT_SECONDS, "resolving remote N5/Zarr container '" + url + "'");
            } catch (final RuntimeException | IOException e) {
                SNTUtils.log("Could not resolve remote URL '" + url + "' as an N5/Zarr container ("
                        + e.getMessage() + "); trying as a conventional image URL instead");
            }
            final ImgPlus<?> remoteImg;
            try {
                remoteImg = SNTUtils.runWithTimeout(() -> ImgUtils.open(url), NETWORK_TIMEOUT_SECONDS,
                        "opening remote image '" + url + "'");
            } catch (final IOException e) {
                throw new IllegalArgumentException("Could not open URL: " + url + " (" + e.getMessage() + ")", e);
            }
            if (remoteImg == null)
                throw new IllegalArgumentException("Could not open URL: " + url);
            return remoteImg;
        }

        final File file = new File(filePathOrUrl);
        final String lower = file.getName().toLowerCase();

        if (lower.endsWith(".ims")) {
            final String basePath = file.getAbsolutePath();
            final String xmlPath = basePath.substring(0, basePath.length() - 4) + ".xml";
            try {
                if (new File(xmlPath).exists()) {
                    try {
                        SNTUtils.log("BVV: reusing existing XML sidecar: " + xmlPath);
                        return lockImarisReads(loadXml(xmlPath));
                    } catch (final RuntimeException | SpimDataException e) {
                        // The Imaris file itself is the problem: regenerating the sidecar cannot help
                        if (e instanceof Hdf5LockingException hle) throw hle;
                        SNTUtils.log("BVV: XML sidecar is unusable (" + rootMessage(e) + "), regenerating it");
                    }
                }
                return regenerateImsSidecar(file, xmlPath);
            } catch (final IOException | SpimDataException e) {
                throw new IllegalArgumentException("Could not open IMS file: " + rootMessage(e), e);
            }
        }

        if (lower.endsWith(".xml")) {
            try {
                return lockImarisReads(loadXml(filePathOrUrl));
            } catch (final RuntimeException | SpimDataException e) {
                // A stale or broken sidecar next to its Imaris file can be rebuilt from that file
                final File ims = new File(file.getAbsolutePath().replaceFirst("(?i)\\.xml$", ".ims"));
                if (e instanceof Hdf5LockingException hle) throw hle;
                if (ims.isFile() && isImsSidecar(file)) {
                    SNTUtils.log("BVV: could not use '" + file + "' (" + rootMessage(e) + "), regenerating it from "
                            + ims.getName());
                    try {
                        return regenerateImsSidecar(ims, file.getAbsolutePath());
                    } catch (final IOException | SpimDataException | RuntimeException e2) {
                        if (e2 instanceof IllegalArgumentException iae) throw iae;
                        throw new IllegalArgumentException("Could not open IMS file: " + rootMessage(e2), e2);
                    }
                }
                if (e instanceof IllegalArgumentException iae) throw iae;
                throw new IllegalArgumentException("Could not open XML file: " + rootMessage(e), e);
            }
        }

        // Any existing directory is tried as an N5/Zarr discovery root first, regardless of the conventional .n5/.zarr
        // naming suffix: N5/Zarr readers are filesystem-backed and address everything by relative subpath from whatever
        // root they're given, and the discoverer already recurses looking for recognized metadata wherever it is.
        // resolveN5ToSources() throws cleanly when nothing is found, so falling through to the conventional
        // ImgPlus/Bio-Formats path below is safe for genuinely non-N5 directories.
        // Error (OutOfMemoryError and the like) is deliberately not caught here and still propagates
        if (file.isDirectory()) {
            try {
                return resolveN5ToSources(file);
            } catch (final RuntimeException e) {
                SNTUtils.log("No N5/Zarr metadata found at '" + file.getAbsolutePath() + "' (" + e.getMessage()
                        + "); trying as a conventional image directory instead");
            }
        }

        // A user may point at a metadata file *inside* the container instead of the container's root
        // folder. Recognized by filename alone (no naming requirement on the parent directory): covers
        // both legacy N5 ("attributes.json"), Zarr v2 (dotfiles), and Zarr v3 ("zarr.json", no leading dot)
        if (file.isFile() && isN5OrZarrMetadataFile(lower)) {
            try {
                return resolveN5ToSources(file.getParentFile());
            } catch (final RuntimeException e) {
                SNTUtils.log("Could not resolve '" + file.getParentFile() + "' as an N5/Zarr container ("
                        + e.getMessage() + "); trying other strategies");
            }
        }

        // The given path doesn't exist at all: most likely a typo  or doubled trailing path segment
        // (e.g. the container's own name pasted twice, or a stray subpath appended to it). Walk up a
        // few ancestor directories retrying N5/Zarr discovery at each, before giving up entirely.
        if (!file.exists()) {
            File ancestor = file.getParentFile();
            for (int depth = 0; ancestor != null && depth < 4; depth++, ancestor = ancestor.getParentFile()) {
                if (!ancestor.isDirectory()) continue;
                try {
                    final Object resolved = resolveN5ToSources(ancestor);
                    SNTUtils.log("'" + filePathOrUrl + "' does not exist; resolved its nearest existing "
                            + "ancestor instead: " + ancestor.getAbsolutePath());
                    return resolved;
                } catch (final RuntimeException ignored) {
                    // keep climbing
                }
            }
        }

        // Fallback: open as ImgPlus (includes size check before reaching BVV)
        // Large local files are opened lazily: SCIFIO would otherwise read them into the heap whenever they seem to
        // fit in it, which blocks the UI for minutes without any feedback
        final ImgPlus<?> img = isLargeLocalFile(filePathOrUrl) ? ImgUtils.openLazy(filePathOrUrl)
                : ImgUtils.open(filePathOrUrl);
        if (img == null)
            throw new IllegalArgumentException("Could not open file: " + filePathOrUrl);
        return img;
    }

    /** Upper limit (bytes) of {@link #lazyOpenThreshold()} */
    private static final long LAZY_OPEN_MAX_BYTES = 4L << 30;

    /**
     * File size (bytes) above which a local file is opened lazily by {@link #resolvePathToSource(String)}: a quarter
     * of the JVM's max heap, capped at 4GB
     */
    public static long lazyOpenThreshold() {
        return Math.min(Runtime.getRuntime().maxMemory() / 4, LAZY_OPEN_MAX_BYTES);
    }

    /** Whether {@code path} names a TIFF file */
    private static boolean isTiff(final String path) {
        final String name = new File(path).getName().toLowerCase();
        return name.endsWith(".tif") || name.endsWith(".tiff");
    }

    /**
     * Whether {@code path} is a local image file large enough to be opened lazily. The file size is used because it
     * is a lower bound of the size of the pixel data, whether the file is compressed or not. Whole-file compressed
     * files (e.g., {@code .gz}) are excluded: they cannot be read on demand
     */
    public static boolean isLargeLocalFile(final String path) {
        if (path == null || isRemoteUrl(path)) return false;
        final File f = new File(path);
        final String name = f.getName().toLowerCase();
        if (name.endsWith(".gz") || name.endsWith(".bz2") || name.endsWith(".xz") || name.endsWith(".zip"))
            return false;
        return f.isFile() && f.length() > lazyOpenThreshold();
    }

    /** Size (bytes) of a TIFF cell (see {@link ImgUtils#tiffCellBytes(String)}) above which slicing is slow */
    private static final long HEAVY_CELL_BYTES = 8L << 20;

    /**
     * Whether {@code path} is a large local file (see {@link #isLargeLocalFile(String)}) that is slow to slice on
     * demand, so converting it to OME-Zarr is the better option: a TIFF whose cells are big (they are read whole), or
     * a file in any other format, which is read through Bio-Formats and is not designed for on-demand access
     */
    public static boolean hasHeavyCells(final String path) {
        if (!isLargeLocalFile(path)) return false;
        return !isTiff(path) || ImgUtils.tiffCellBytes(path) > HEAVY_CELL_BYTES;
    }

    /**
     * Why a large file is slow to slice, as a verb phrase, e.g., "The file ... ". Meant for files for which
     * {@link #hasHeavyCells(String)} is true
     */
    public static String heavyCellsDescription(final String path) {
        if (isTiff(path))
            return "stores its pixels in blocks of " + SNTUtils.formatBytes(ImgUtils.tiffCellBytes(path))
                    + " that are read whole, so slicing it on demand (e.g., orthogonal views) is slow";
        final String name = new File(path).getName();
        final int dot = name.lastIndexOf('.');
        return (dot < 0 ? "uses a format that is" : "uses the " + name.substring(dot + 1).toUpperCase()
                + " format, which is") + " not designed for on-demand access, so slicing it (e.g., orthogonal views) "
                + "is slow";
    }

    /**
     * Warns about a large TIFF whose cells (see {@link ImgUtils#tiffCellBytes(String)}) are so big that converting it
     * to OME-Zarr is expected to be slow: a slab of {@value ImgUtils#OME_ZARR_SHARD_SIZE} planes would not fit in
     * half of the heap, so cells are evicted and read (and decoded) again for every tile
     *
     * @return the warning, or null if no problem is expected
     */
    public static String slowConversionWarning(final String path) {
        if (!isLargeLocalFile(path) || !isTiff(path)) return null;
        final long cell = ImgUtils.tiffCellBytes(path);
        if (cell <= 0 || cell * ImgUtils.OME_ZARR_SHARD_SIZE <= Runtime.getRuntime().maxMemory() / 2) return null;
        return "The TIFF stores its pixels in blocks of " + SNTUtils.formatBytes(cell) + " that can only be read whole. "
                + "With the memory available to Fiji, conversion may read them many times and take very long. "
                + "If possible, export the image as OME-Zarr directly from the software that created it instead";
    }

    /**
     * Whether {@code lowerCaseFileName} is a recognized N5/OME-Zarr metadata filename (root or
     * group/dataset level), regardless of the container directory's own naming convention.
     */
    private static boolean isN5OrZarrMetadataFile(final String lowerCaseFileName) {
        return switch (lowerCaseFileName) {
            case "attributes.json" /* N5 */, "zarr.json" /* Zarr v3 */,
                 ".zattrs", ".zgroup", ".zarray" /* Zarr v2 */ -> true;
            default -> false;
        };
    }

    /**
     * Whether {@code path} is a remote URL (e.g. {@code https://.../dataset.ome.zarr},
     * {@code s3://bucket/key}, {@code gs://bucket/key}) rather than a local filesystem path.
     * Also recognizes the same URLs after their scheme separator has been collapsed from "://" to
     * ":/" by {@link File}'s own path normalization (see {@link #restoreUrlScheme(String)}) -- this
     * happens whenever a URL is round-tripped through a {@code File}-typed SciJava parameter, e.g. a
     * user typing a URL into {@code BigDataLoaderCmd}'s "Main volume" field. Neither Windows drive
     * letters ({@code C:\...}) nor UNC paths ({@code \\server\share}) match either form, so local
     * paths are never misidentified
     */
    public static boolean isRemoteUrl(final String path) {
        if (path == null) return false;
        if (path.matches("^[a-zA-Z][a-zA-Z0-9+.-]+:/{1,2}.*")) return true; // intact, or Unix-mangled. NB: 2+ chars: C:/ is a drive
        return path.matches("^[a-zA-Z][a-zA-Z0-9+.-]+:\\\\.*"); // Windows-mangled (backslash throughout)
    }

    /**
     * Restores a URL's "://" scheme separator if {@link File}'s path normalization collapsed it to a
     * single slash (see {@link #isRemoteUrl(String)}). A no-op if the separator is already intact.
     */
    public static String restoreUrlScheme(final String url) {
        if (url == null) return null;
        if (url.matches("^[a-zA-Z][a-zA-Z0-9+.-]+:\\\\.*")) {
            // Windows: restore the scheme separator first, then convert the remaining path
            // separators (which File also rewrote to "\") back to "/"
            return url.replaceFirst("^([a-zA-Z][a-zA-Z0-9+.-]+):\\\\", "$1://").replace('\\', '/');
        }
        return url.replaceFirst("^([a-zA-Z][a-zA-Z0-9+.-]*):/(?!/)", "$1://");
    }

    /**
     * Converts a (possibly user-typed) {@link File} back to the string form expected by this class's
     * methods (e.g., {@link #describe(String)}, {@link #openChannel(String, int, int)} and
     * {@link #resolvePathToSource(String)}). Intended for SciJava {@code File} parameters (e.g.,
     * {@code #@File(style="both", persist=false)}) that accept both local paths and remote URLs.
     * {@code File#getAbsolutePath()} mangles remote URLs (e.g., {@code https://.../dataset.ome.zarr}) by
     * prepending the current working directory, since a URL scheme is not a recognized absolute-path prefix.
     * Even {@code File#getPath()} is not a clean escape hatch: by the time the typed text becomes a
     * {@code File}, its constructor has already collapsed the "://" of the URL to ":/" (consecutive
     * slashes are merged), which is repaired by {@link #restoreUrlScheme(String)}.
     *
     * @param f the file (local path or URL)
     * @return the absolute path of a local file, or the (repaired) URL of a remote one. Null if {@code f} is null
     */
    public static String toPathString(final File f) {
        if (f == null) return null;
        return isRemoteUrl(f.getPath()) ? restoreUrlScheme(f.getPath()) : f.getAbsolutePath();
    }

    /** Derives a display name from a URL's last path segment (ignoring a trailing slash, if any). */
    private static String displayNameFromUrl(final String url) {
        final String trimmed = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        final int idx = trimmed.lastIndexOf('/');
        return idx >= 0 ? trimmed.substring(idx + 1) : trimmed;
    }

    // -- IMS XML patching --

    /**
     * Patches an IMS XML sidecar file, replacing all {@code "(name not specified)"}
     * placeholders with sequential channel names derived from the base name.
     *
     * @param xmlPath path to the XML sidecar
     * @param base    base name to use (typically the IMS filename without extension)
     * @throws IOException if the file cannot be read or written
     */
    public static void patchImsXml(final String xmlPath, final String base) throws IOException {
        final Path path = Paths.get(xmlPath);
        String xml = Files.readString(path);
        int ch = 1;
        while (xml.contains("(name not specified)"))
            xml = xml.replaceFirst("\\(name not specified\\)", base + " (Ch" + ch++ + ")");
        Files.writeString(path, xml);
    }

    // -- CalibratedSource --

    /**
     * Wraps a {@link bdv.util.RandomAccessibleIntervalSource} and overrides
     * {@link #getVoxelDimensions()} to carry the physical unit (e.g. "µm").
     * Without this, BDV's {@code ScaleBarOverlayRenderer} reads {@code "pixel"}
     * from {@code RandomAccessibleIntervalSource.getVoxelDimensions()} and the
     * scale bar label is wrong even when calibration is applied.
     *
     * @param <T> the pixel type
     */
    public static class CalibratedSource<T extends NumericType<T>> extends bdv.util.RandomAccessibleIntervalSource<T> {

        private FinalVoxelDimensions voxelDimensions;
        private final AffineTransform3D calibrationTransform;
        private final RandomAccessibleInterval<T> fullRai;
        private final int timeDim; // index of the T axis in fullRai, or -1 if no time axis

        /**
         * Full constructor. When {@code timeDim >= 0}, {@link #getSource(int, int)}
         * slices the RAI along that axis so each BVV timepoint returns the correct
         * frame. {@code RandomAccessibleIntervalSource} ignores the timepoint argument
         * entirely, causing all frames to show frame 0 for timelapse data.
         */
        public CalibratedSource(final RandomAccessibleInterval<T> rai,
                                final T type,
                                final AffineTransform3D sourceTransform,
                                final String name,
                                final double[] cal,
                                final String unit,
                                final int timeDim) {
            super(timeDim >= 0 ? Views.hyperSlice(rai, timeDim, 0) : rai,
                    type, sourceTransform, name);
            this.calibrationTransform = sourceTransform;
            this.fullRai = rai;
            this.timeDim = timeDim;
            this.voxelDimensions = new FinalVoxelDimensions(
                    unit != null && !unit.isBlank() ? unit : "pixel",
                    cal[0], cal[1], cal.length > 2 ? cal[2] : 1.0);
        }

        /** Convenience constructor for sources without a time axis (timeDim = -1). */
        public CalibratedSource(final RandomAccessibleInterval<T> rai,
                                final T type,
                                final AffineTransform3D sourceTransform,
                                final String name,
                                final double[] cal,
                                final String unit) {
            this(rai, type, sourceTransform, name, cal, unit, -1);
        }

        /**
         * Updates the voxel calibration (spacing and unit) of this source.
         * Mutates the source transform diagonal and replaces the
         * {@link VoxelDimensions} so the BVV scale bar reflects the new values.
         *
         * @param cal  voxel spacing {x, y, z}
         * @param unit physical unit string (e.g. "µm")
         */
        public void setCalibration(final double[] cal, final String unit) {
            calibrationTransform.set(cal[0], 0, 0);
            calibrationTransform.set(cal[1], 1, 1);
            calibrationTransform.set(cal.length > 2 ? cal[2] : 1.0, 2, 2);
            voxelDimensions = new FinalVoxelDimensions(
                    unit != null && !unit.isBlank() ? unit : "pixel",
                    cal[0], cal[1], cal.length > 2 ? cal[2] : 1.0);
        }

        @Override
        public RandomAccessibleInterval<T> getSource(final int t, final int level) {
            if (timeDim < 0) return super.getSource(t, level);
            final long tClamped = Math.min(Math.max(t, 0), fullRai.dimension(timeDim) - 1);
            return Views.hyperSlice(fullRai, timeDim, tClamped);
        }

        /**
         * Overridden for the same reason as {@link #getSource(int, int)}: BDV's actual on-screen
         * rendering goes through {@code getInterpolatedSource(t, level, method)}, not {@code getSource()}
         * directly. {@code RandomAccessibleIntervalSource}'s own implementation builds the interpolated/
         * extended view once from the (fixed, single-timepoint) RAI passed to its constructor is always the t=0 slice.
         * Without this override the time slider and status text update correctly (they're driven by
         * {@code numTimepoints} alone) while the rendered image stays frozen on frame 0. Rebuilding the interpolation
         * from our own time-aware {@link #getSource(int, int)} on every call fixes this
         */
        @Override
        public net.imglib2.RealRandomAccessible<T> getInterpolatedSource(final int t, final int level,
                                                                          final bdv.viewer.Interpolation method) {
            if (timeDim < 0) return super.getInterpolatedSource(t, level, method);
            final net.imglib2.RandomAccessible<T> extended = Views.extendZero(getSource(t, level));
            return (method == bdv.viewer.Interpolation.NLINEAR)
                    ? Views.interpolate(extended, new net.imglib2.interpolation.randomaccess.ClampingNLinearInterpolatorFactory<>())
                    : Views.interpolate(extended, new net.imglib2.interpolation.randomaccess.NearestNeighborInterpolatorFactory<>());
        }

        @Override
        public VoxelDimensions getVoxelDimensions() {
            return voxelDimensions;
        }
    }

    /**
     * Holds the sources produced by opening an N5 or OME-Zarr container via
     * {@code n5-ij}/{@code n5-universe}/{@code n5-viewer_fiji} (see
     * {@link #resolvePathToSource(String)}). Unlike {@link AbstractSpimData},
     * there is no BDV-XML descriptor involved: sources are built directly from
     * the container's own N5/OME-NGFF metadata via
     * {@link N5Viewer#buildN5Sources}.
     *
     * @param sources       One {@link SourceAndConverter} per channel/setup, in discovery order.
     * @param numTimepoints Number of timepoints shared by all sources.
     * @param name          Display name derived from the container's directory name.
     * @param chunkShape    Chunk (block) shape of the full-resolution array in N5 axis order (x, y, z[, c, t]), or
     *                      {@code null} if unknown.
     * @param remote        Whether the container is read over the network (as opposed to a local file).
     */
    public record N5Sources(List<SourceAndConverter<?>> sources, int numTimepoints, String name, int[] chunkShape,
                            boolean remote) {

        /** Creates sources of a local container whose chunk shape is known */
        public N5Sources(final List<SourceAndConverter<?>> sources, final int numTimepoints, final String name,
                         final int[] chunkShape) {
            this(sources, numTimepoints, name, chunkShape, false);
        }

        /** Creates sources whose chunk shape is unknown */
        public N5Sources(final List<SourceAndConverter<?>> sources, final int numTimepoints, final String name) {
            this(sources, numTimepoints, name, null, false);
        }
    }

    /**
     * Timeout (ms) for {@link #probeS3Region(String)}'s single HEAD request: generous enough for a slow
     * connection, but short enough that a fully unreachable host does not stall discovery for long
     */
    private static final int S3_PROBE_TIMEOUT_MS = 8000;

    /**
     * Response header S3 uses to report a bucket's actual region, present even on an anonymous request
     * routed to the wrong region (see {@link #probeS3Region(String)})
     */
    private static final String S3_REGION_HEADER = "x-amz-bucket-region";

    /** Region assumed when {@link #probeS3Region(String)} cannot determine a bucket's actual region */
    private static final Region S3_FALLBACK_REGION = Region.US_EAST_1;

    /**
     * Opens a bare {@code s3://bucket/key} container's {@link N5Reader} with an explicit region, without
     * requiring the caller (or the URI itself) to name it. A plain {@code s3://} URI carries no region
     * info, and {@link N5Importer.N5ViewerReaderFun} builds its {@link N5Factory} with no region
     * override, so such a URI otherwise fails to even construct an S3 client.
     * <p>
     * Deliberately leaves credentials untouched: {@code n5-aws-s3} already tries anonymous access first
     * and falls back to {@code DefaultCredentialsProvider} (env vars, {@code ~/.aws/credentials}, IAM
     * role, etc.) if that is rejected, which is exactly right for a private bucket. Setting our own
     * {@code AnonymousCredentialsProvider} instance here would defeat that fallback, since it is gated on
     * a reference check against their own internal instance
     *
     * @param uri    the {@code s3://bucket/key...} URI
     * @param region the region to open {@code uri} with (see {@link #probeS3Region})
     * @return an {@link N5Reader} backed by region-resolved S3 access
     */
    private static N5Reader openS3Reader(final String uri, final Region region) {
        final N5Factory factory = new N5Factory();
        factory.getOptions().cacheAttributes(true); // N5Factory#cacheAttributes(boolean) is deprecated
        return factory.s3Configuration(builder -> builder.region(region)).openReader(uri);
    }

    /**
     * Walks {@code error}'s cause chain for an {@link software.amazon.awssdk.awscore.exception.AwsServiceException}
     * carrying the {@value #S3_REGION_HEADER} response header - present on a region-mismatch failure even though the
     * request itself failed, since S3 needs it to redirect the caller - and returns the region it names. Used by
     * {@link #resolveN5ToSources(String, String)} to retry once with the region S3 itself  reports, when
     * {@link #probeS3Region}'s own guess turns out to be wrong.
     *
     * @param error the failure to inspect
     * @return the region {@code error} reports, or {@code null} if none is found anywhere in its cause chain
     */
    private static Region correctedRegionFrom(final Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof final software.amazon.awssdk.awscore.exception.AwsServiceException se && se.awsErrorDetails() != null
                    && se.awsErrorDetails().sdkHttpResponse() != null) {
                final String discovered = se.awsErrorDetails().sdkHttpResponse()
                        .firstMatchingHeader(S3_REGION_HEADER).orElse(null);
                if (discovered != null) return Region.of(discovered);
            }
        }
        return null;
    }

    /**
     * Determines {@code bucket}'s actual AWS region via one unauthenticated HEAD request to its global
     * endpoint: S3 always echoes the {@value #S3_REGION_HEADER} response header, even for a request with
     * no credentials routed to the wrong region, since it needs that header to redirect the caller. Falls
     * back to {@link #S3_FALLBACK_REGION} if the header is absent or the probe itself fails (e.g. no
     * network), so callers always get a region to build an S3 client with
     *
     * @param bucket the bucket name (no scheme/key)
     * @return the discovered region, or {@link #S3_FALLBACK_REGION} if it could not be determined
     */
    private static Region probeS3Region(final String bucket) {
        try {
            final HttpURLConnection conn = (HttpURLConnection)
                    URI.create("https://" + bucket + ".s3.amazonaws.com/").toURL().openConnection();
            conn.setRequestMethod("HEAD");
            conn.setConnectTimeout(S3_PROBE_TIMEOUT_MS);
            conn.setReadTimeout(S3_PROBE_TIMEOUT_MS);
            final String discovered = conn.getHeaderField(S3_REGION_HEADER);
            conn.disconnect();
            return (discovered == null) ? S3_FALLBACK_REGION : Region.of(discovered);
        } catch (final IOException | RuntimeException e) {
            SNTUtils.log("Could not determine region of s3 bucket '" + bucket + "' (" + e.getMessage()
                    + "); assuming " + S3_FALLBACK_REGION);
            return S3_FALLBACK_REGION;
        }
    }

    /**
     * Opens an N5 or OME-Zarr container directly via {@code n5-ij}/{@code n5-universe}/{@code n5-viewer_fiji}.
     *
     * @param dir the {@code .n5} or {@code .zarr} directory
     * @return the resolved sources
     * @throws IllegalArgumentException if the container cannot be opened or no
     *                                  recognized metadata is found
     */
    private static N5Sources resolveN5ToSources(final File dir) {
        if (!sc.fiji.snt.util.ImgUtils.hasN5ZarrMetadata(dir))
            throw new IllegalArgumentException("'" + dir.getName() + "' is not a valid N5/Zarr container (no metadata found)");
        return resolveN5ToSources(dir.getAbsolutePath(), dir.getName());
    }

    /**
     * Opens an N5 or OME-Zarr container directly via {@code n5-ij}/{@code n5-universe}/{@code n5-viewer_fiji}.
     *
     * @param rootPath local directory path, or remote URL (e.g. {@code https://}, {@code s3://}), of the
     *                 {@code .n5} or {@code .zarr} container
     * @param name     display name for the resulting {@link N5Sources}
     * @return the resolved sources
     * @throws IllegalArgumentException if the container cannot be opened or no
     *                                  recognized metadata is found
     */
    private static N5Sources resolveN5ToSources(final String rootPath, final String name) {
        if (rootPath.toLowerCase(Locale.ROOT).startsWith("s3://"))
            return resolveS3ToSources(rootPath, name);
        // N5ViewerReaderFun reports failures through IJ.error() (a modal dialog) instead of throwing, and returns
        // null. Redirect them to the log: the caller handles the exception below
        final boolean redirecting = ij.IJ.redirectingErrorMessages();
        try {
            ij.IJ.redirectErrorMessages(true);
            final N5Reader n5 = new N5Importer.N5ViewerReaderFun().apply(rootPath);
            ij.IJ.redirectErrorMessages(redirecting);
            if (n5 == null)
                throw new IllegalArgumentException("Could not open N5/Zarr container: " + rootPath);
            return discoverAndBuild(n5, rootPath, name);
        } catch (final IOException | RuntimeException e) {
            throw new IllegalArgumentException("Could not open N5/Zarr container: " + e.getMessage(), e);
        } finally {
            ij.IJ.redirectErrorMessages(redirecting);
        }
    }

    /**
     * s3-specific variant of {@link #resolveN5ToSources(String, String)}: resolves {@code uri}'s bucket
     * region (see {@link #probeS3Region}) and, if opening/discovering with it fails with a
     * region-mismatch error, retries the whole sequence once with the region S3 itself reports in that
     * failure (see {@link #correctedRegionFrom}) - which can happen if the probe guessed wrong or fell
     * back to {@link #S3_FALLBACK_REGION}
     *
     * @param uri  the {@code s3://bucket/key...} URI
     * @param name display name for the resulting {@link N5Sources}
     * @return the resolved sources
     * @throws IllegalArgumentException if the container cannot be opened (with the probed region, or the
     *                                  corrected one) or no recognized metadata is found
     */
    private static N5Sources resolveS3ToSources(final String uri, final String name) {
        final Region guessed = probeS3Region(URI.create(uri).getHost());
        try {
            return discoverAndBuild(openS3Reader(uri, guessed), uri, name);
        } catch (final IOException | RuntimeException e) {
            final Region corrected = correctedRegionFrom(e);
            if (corrected == null || corrected.equals(guessed))
                throw new IllegalArgumentException("Could not open N5/Zarr container: " + e.getMessage(), e);
            SNTUtils.log("S3 region mismatch opening '" + uri + "' (assumed " + guessed
                    + "); retrying with region reported by S3: " + corrected);
            try {
                return discoverAndBuild(openS3Reader(uri, corrected), uri, name);
            } catch (final IOException | RuntimeException e2) {
                throw new IllegalArgumentException("Could not open N5/Zarr container: " + e2.getMessage(), e2);
            }
        }
    }

    /**
     * Discovers recognized N5/OME-NGFF metadata in {@code n5} and builds the resulting {@link N5Sources}.
     * Shared by both the conventional (local/https) and s3-specific (see {@link #resolveS3ToSources})
     * opening paths
     *
     * @param n5       the already-open reader
     * @param rootPath the container's path/URI, used only for logging/error messages
     * @param name     display name for the resulting {@link N5Sources}
     * @return the resolved sources
     * @throws IOException              propagated from {@link #buildN5Sources}
     * @throws IllegalArgumentException if no recognized metadata is found
     */
    private static N5Sources discoverAndBuild(final N5Reader n5, final String rootPath, final String name)
            throws IOException {
        if (n5 == null)
            throw new IllegalArgumentException("Could not open N5/Zarr container: " + rootPath);

        final N5TreeNode root = N5DatasetDiscoverer.discover(n5,
                Arrays.asList(N5ViewerCreator.n5vParsers),
                Arrays.asList(N5ViewerCreator.n5vGroupParsers));
        final List<N5Metadata> found = new ArrayList<>();
        collectMetadata(root, found);
        if (found.isEmpty())
            throw new IllegalArgumentException(
                    "No recognized N5/OME-NGFF metadata found at '" + rootPath + "'.");

        final List<N5Metadata> selected = N5Viewer.unwrapMultichannelSelections(new DataSelection(n5, found));
        SNTUtils.log("BVV: opening N5/Zarr container via n5-viewer_fiji: " + rootPath
                + " (" + found.size() + " dataset(s) found)");
        return buildN5Sources(n5, selected, name);
    }

    /**
     * Builds {@link N5Sources} from a user-made {@link DataSelection} (e.g.
     * from an interactive {@code DatasetSelectorDialog}), reusing the same
     * source-building logic as the automatic discovery in
     * {@link #resolvePathToSource(String)}. Intended as a fallback UI for
     * containers whose structure {@link #resolvePathToSource(String)} could
     * not resolve on its own.
     *
     * @param selection the user's dataset selection
     * @param name      display name for the resulting {@link N5Sources}
     * @return the resolved sources
     * @throws IllegalArgumentException if no displayable sources are found
     */
    public static N5Sources resolveN5Selection(final DataSelection selection, final String name) {
        try {
            final List<N5Metadata> selected = N5Viewer.unwrapMultichannelSelections(selection);
            return buildN5Sources(selection.n5, selected, name);
        } catch (final IOException e) {
            throw new IllegalArgumentException("Could not open N5/Zarr selection: " + e.getMessage(), e);
        }
    }

    /**
     * Recursively collects the metadata of every node in the tree that has any, without descending into a matched
     * node's own children (e.g. resolution-level subfolders inside a multiscale group, which are not separate datasets)
     */
    private static void collectMetadata(final N5TreeNode node, final List<N5Metadata> found) {
        final N5Metadata m = node.getMetadata();
        if (m != null) {
            found.add(m);
            return;
        }
        for (final N5TreeNode child : node.childrenList())
            collectMetadata(child, found);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static N5Sources buildN5Sources(
            final N5Reader n5, final List<N5Metadata> selected, final String name) throws IOException {
        final boolean remote = isRemote(n5);
        final SharedQueue sharedQueue = new SharedQueue(sc.fiji.snt.viewer.BvvUtils.fetcherThreads(remote));
        sc.fiji.snt.viewer.BvvUtils.trackQueue(sharedQueue);
        final N5Reader reader = Boolean.getBoolean("snt.profile.n5") ? sc.fiji.snt.viewer.BvvProfiler.wrap(n5) : n5;
        final List<ConverterSetup> converterSetups = new ArrayList<>();
        final List<SourceAndConverter<?>> sourcesAndConverters = new ArrayList<>();
        final int numTimepoints = N5Viewer.buildN5Sources(
                reader, selected, sharedQueue, converterSetups, (List) sourcesAndConverters, BdvOptions.options());
        if (sourcesAndConverters.isEmpty())
            throw new IllegalArgumentException("No displayable sources found for '" + name + "'.");
        return new N5Sources(new ArrayList<>(sourcesAndConverters), numTimepoints, name,
                chunkShapeOf(n5, selected), remote);
    }

    /** Whether {@code n5} is read over the network, i.e., its URI has a scheme other than {@code file} */
    private static boolean isRemote(final N5Reader n5) {
        try {
            final java.net.URI uri = n5.getURI();
            final String scheme = (uri == null) ? null : uri.getScheme();
            return scheme != null && !"file".equalsIgnoreCase(scheme);
        } catch (final RuntimeException ex) {
            return false;
        }
    }

    /**
     * Gets the chunk shape of the full-resolution array of the first selected dataset (for multiscale metadata, its
     * first, i.e., finest, level)
     *
     * @return the chunk shape in N5 axis order, or {@code null} if it could not be determined
     */
    private static int[] chunkShapeOf(final N5Reader n5, final List<N5Metadata> selected) {
        for (final N5Metadata m : selected) {
            String path = m.getPath();
            if (m instanceof org.janelia.saalfeldlab.n5.universe.metadata.N5MetadataGroup<?> group
                    && group.getPaths().length > 0) {
                path = group.getPaths()[0];
            }
            try {
                final org.janelia.saalfeldlab.n5.DatasetAttributes attrs = n5.getDatasetAttributes(path);
                if (attrs != null) return attrs.getChunkSize();
            } catch (final RuntimeException ex) {
                SNTUtils.log("Could not read chunk shape of '" + path + "': " + ex.getMessage());
            }
        }
        return null;
    }

    /**
     * Writes a BDV-compatible XML descriptor for an N5 dataset. The resulting
     * XML can be opened by BigDataViewer, BigVolumeViewer, or any BDV-based
     * tool via {@code XmlIoSpimDataMinimal.load()}.
     * <p>
     * The descriptor references the N5 container using a relative path (assumes
     * the XML sits next to the N5 directory). A single ViewSetup (id&nbsp;0) is
     * created with the supplied voxel size and calibration unit.
     *
     * @param xmlFile     the XML file to write (will be overwritten if it exists)
     * @param n5DirName   name of the N5 container directory (relative to the XML
     *                    file's parent; e.g., {@code "dataset_unmixed"})
     * @param levelDims   per-level dimensions: {@code levelDims[level] = {x, y, z}}
     * @param voxelSize   physical voxel size at level&nbsp;0: {@code {sx, sy, sz}}
     * @param unit        calibration unit (e.g., {@code "um"}, {@code "pixel"})
     * @param nTimepoints number of timepoints in the dataset
     * @param setupName   display name for the single ViewSetup (e.g.,
     *                    {@code "unmixed"})
     * @throws IOException if the file cannot be written
     */
    public static void writeBdvN5Xml(final File xmlFile,
                                      final String n5DirName,
                                      final long[][] levelDims,
                                      final double[] voxelSize,
                                      final String unit,
                                      final int nTimepoints,
                                      final String setupName) throws IOException {
        writeBdvN5Xml(xmlFile, n5DirName, levelDims, voxelSize, unit, nTimepoints, setupName, 1);
    }

    public static void writeBdvN5Xml(final File xmlFile,
                                      final String n5DirName,
                                      final long[][] levelDims,
                                      final double[] voxelSize,
                                      final String unit,
                                      final int nTimepoints,
                                      final String setupName,
                                      final int nChannels) throws IOException {
        final int nLevels = levelDims.length;
        final String vs = String.format(Locale.US, "%g %g %g",
                voxelSize[0], voxelSize[1], voxelSize[2]);
        final String sizeStr = String.format("%d %d %d",
                levelDims[0][0], levelDims[0][1], levelDims[0][2]);

        final StringBuilder subdivisions = new StringBuilder();
        final StringBuilder resolutions = new StringBuilder();
        for (int level = 0; level < nLevels; level++) {
            final long[] ld = levelDims[level];
            final int scale = (int) Math.pow(2, level);
            subdivisions.append(String.format("          %d %d %d\n",
                    Math.min(ld[0], 64), Math.min(ld[1], 64), Math.min(ld[2], 64)));
            resolutions.append(String.format("          %d %d %d\n",
                    scale, scale, scale));
        }

        // ViewSetups: one per channel
        final StringBuilder viewSetups = new StringBuilder();
        final StringBuilder channels = new StringBuilder();
        for (int ch = 0; ch < nChannels; ch++) {
            final String chName = nChannels > 1 ? setupName + " Ch" + ch : setupName;
            viewSetups.append(String.format(Locale.US,
                    """
                                  <ViewSetup>
                                    <id>%d</id>
                                    <name>%s</name>
                                    <size>%s</size>
                                    <voxelSize>
                                      <unit>%s</unit>
                                      <size>%s</size>
                                    </voxelSize>
                                    <attributes>
                                      <channel>%d</channel>
                                    </attributes>
                                  </ViewSetup>
                            """,
                    ch, chName, sizeStr, unit, vs, ch));
            channels.append(String.format(
                    """
                                    <Channel>
                                      <id>%d</id>
                                      <name>%s</name>
                                    </Channel>
                            """,
                    ch, chName));
        }

        // MipmapResolutions: one block per setup (all share same pyramid)
        final StringBuilder mipmaps = createMipmaps(nChannels, subdivisions, resolutions);

        // ViewRegistrations: one per timepoint × channel
        final StringBuilder registrations = createRegistrations(voxelSize, nTimepoints, nChannels);

        final String xml = String.format(
                """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <SpimData version="0.2">
                          <BasePath type="relative">.</BasePath>
                          <SequenceDescription>
                            <ImageLoader format="bdv.n5" version="1.0">
                              <n5 type="relative">%s</n5>
                            </ImageLoader>
                            <ViewSetups>
                        %s\
                              <Attributes name="channel">
                        %s\
                              </Attributes>
                            </ViewSetups>
                            <Timepoints type="range">
                              <first>0</first>
                              <last>%d</last>
                            </Timepoints>
                        %s\
                          </SequenceDescription>
                          <ViewRegistrations>
                        %s\
                          </ViewRegistrations>
                        </SpimData>
                        """,
                n5DirName, viewSetups, channels, nTimepoints - 1,
                mipmaps, registrations);

        try (final PrintWriter pw = new PrintWriter(xmlFile)) {
            pw.print(xml);
        }
    }

    private static StringBuilder createRegistrations(double[] voxelSize, int nTimepoints, int nChannels) {
        final StringBuilder registrations = new StringBuilder();
        for (int t = 0; t < nTimepoints; t++) {
            for (int ch = 0; ch < nChannels; ch++) {
                registrations.append(String.format(Locale.US,
                        """
                                      <ViewRegistration timepoint="%d" setup="%d">
                                        <ViewTransform type="affine">
                                          <affine>%g 0.0 0.0 0.0 0.0 %g 0.0 0.0 0.0 0.0 %g 0.0</affine>
                                        </ViewTransform>
                                      </ViewRegistration>
                                """,
                        t, ch, voxelSize[0], voxelSize[1], voxelSize[2]));
            }
        }
        return registrations;
    }

    private static StringBuilder createMipmaps(int nChannels, StringBuilder subdivisions, StringBuilder resolutions) {
        final StringBuilder mipmaps = new StringBuilder();
        for (int ch = 0; ch < nChannels; ch++) {
            mipmaps.append(String.format(
                    """
                                <MipmapResolutions setup="%d">
                                  <subdivisions>
                            %s\
                                  </subdivisions>
                                  <resolutions>
                            %s\
                                  </resolutions>
                                </MipmapResolutions>
                            """,
                    ch, subdivisions, resolutions));
        }
        return mipmaps;
    }

    /**
     * Thrown when an HDF5 (e.g., Imaris) file cannot be opened because its file system does not support the file
     * locking requested by HDF5, as is common on network shares. See {@link #hdf5LockingCommand()}
     */
    public static class Hdf5LockingException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        Hdf5LockingException(final String message, final Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Checks if {@code t}, or any of its causes, is a {@link Hdf5LockingException}
     *
     * @param t the exception to inspect
     * @return true if file locking is the reason for the failure
     */
    public static boolean isHdf5LockingFailure(final Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause())
            if (c instanceof Hdf5LockingException) return true;
        return false;
    }

    /**
     * Returns the single-line command that disables HDF5 file locking on the current platform (to be run in a
     * terminal, before restarting Fiji). Plain ASCII and without quotes, so that it can be pasted in any shell
     * (zsh, bash, Command Prompt) as is
     *
     * @return the command
     */
    public static String hdf5LockingCommand() {
        if (PlatformUtils.isWindows()) return "setx HDF5_USE_FILE_LOCKING FALSE";
        if (PlatformUtils.isMac()) return "launchctl setenv HDF5_USE_FILE_LOCKING FALSE";
        return "export HDF5_USE_FILE_LOCKING=FALSE";
    }

    /**
     * Describes where {@link #hdf5LockingCommand()} should be run
     *
     * @return a short, platform-specific instruction
     */
    public static String hdf5LockingInstructions() {
        if (PlatformUtils.isWindows()) return "Run this in a Command Prompt, then restart Fiji";
        if (PlatformUtils.isMac()) return "Run this in Terminal, then restart Fiji (it applies until the next reboot)";
        return "Run this in the terminal used to start Fiji, then start Fiji from that same terminal";
    }

    /** Matches path elements of a BDV XML file stored relative to the XML location */
    private static final Pattern XML_RELATIVE_PATH = Pattern.compile("type=\"relative\">([^<]*)<");

    private static boolean isUncPath(final String path) {
        return File.separatorChar == '\\' && (path.startsWith("\\\\") || path.startsWith("//"));
    }

    private static String rootMessage(final Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root)
            root = root.getCause();
        final String msg = root.getMessage();
        return (msg == null || msg.isBlank()) ? root.getClass().getSimpleName() : msg;
    }

    private static boolean hasAuthorityCause(final Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause())
            if (c.getMessage() != null && c.getMessage().contains("authority component")) return true;
        return false;
    }

    /**
     * Loads a BDV XML file. Unlike {@code new XmlIoSpimDataMinimal().load(xmlPath)}, this also works for XML files
     * on Windows network shares (UNC paths)
     */
    private static SpimDataMinimal loadXml(final String xmlPath) throws SpimDataException {
        if (!isUncPath(xmlPath)) {
            try {
                return new XmlIoSpimDataMinimal().load(xmlPath);
            } catch (final RuntimeException e) {
                if (!hasAuthorityCause(e)) throw e;
            }
        }
        return loadXmlViaLocalCopy(xmlPath);
    }

    // spim_data converts the XML location into a file URI. For UNC locations that URI has an authority
    // component (file://server/share/...), which java.io.File rejects. Loading a local copy of the XML,
    // in which relative paths were made absolute, avoids that conversion altogether
    // (package-private for testing)
    static SpimDataMinimal loadXmlViaLocalCopy(final String xmlPath) throws SpimDataException {
        Path tmp = null;
        try {
            final Path xml = Paths.get(xmlPath).toAbsolutePath();
            final Path dir = xml.getParent();
            final String content = Files.readString(xml);
            final String patched = XML_RELATIVE_PATH.matcher(content).replaceAll(m -> {
                final String abs = dir.resolve(m.group(1)).normalize().toString()
                        .replace("&", "&amp;").replace("<", "&lt;");
                return Matcher.quoteReplacement("type=\"absolute\">" + abs + "<");
            });
            tmp = Files.createTempFile("snt-bdv-", ".xml");
            Files.writeString(tmp, patched);
            return new XmlIoSpimDataMinimal().load(tmp.toString());
        } catch (final IOException e) {
            throw new IllegalArgumentException("Could not read '" + xmlPath + "': " + e.getMessage(), e);
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (final IOException ignored) {
                    // temp file, nothing else to do
                }
            }
        }
    }

    /**
     * Forces the (lazy) opening of the image loader of {@code spimData} and reports why it failed, if it did. This
     * must be the first access to the loader: bdv's {@code ImarisImageLoader} flags itself as open before reading
     * the file, so after a failed attempt it returns {@code null} setup loaders and caches, which only surface later
     * as an opaque NullPointerException in BDV/BVV
     */
    private static void validateLoader(final AbstractSpimData<?> spimData) {
        final var seq = spimData.getSequenceDescription();
        if (!(seq.getImgLoader() instanceof bdv.ViewerImgLoader loader)) return;
        try {
            if (loader.getCacheControl() == null)
                throw new IllegalStateException("image loader did not initialize");
            final var setups = seq.getViewSetupsOrdered();
            if (!setups.isEmpty() && loader.getSetupImgLoader(setups.getFirst().getId()) == null)
                throw new IllegalStateException("image loader has no data for channel 1");
        } catch (final RuntimeException e) {
            throw openFailure(e);
        }
    }

    /** "lock", "locking" or "locked" as whole words, so that e.g. "superblock" is not a match */
    private static final Pattern LOCK_FAILURE = Pattern.compile("\\block(ing|ed)?\\b|unable to lock",
            Pattern.CASE_INSENSITIVE);

    /** Translates a failure to open an HDF5/Imaris file into an exception with an actionable message */
    private static IllegalArgumentException openFailure(final RuntimeException e) {
        if (e instanceof Hdf5LockingException hle) return hle;
        final String reason = rootMessage(e);
        if (LOCK_FAILURE.matcher(reason).find())
            return new Hdf5LockingException("The file system does not support the file locking requested by HDF5 ("
                    + reason + "). " + hdf5LockingInstructions() + ": " + hdf5LockingCommand(), e);
        return new IllegalArgumentException("The image file could not be opened (" + reason + "). Check that "
                + "the file is readable and not in use by another application", e);
    }

    /** Checks if {@code xml} is a BDV XML file that reads an Imaris file, i.e., a sidecar that SNT can rebuild */
    private static boolean isImsSidecar(final File xml) {
        try (java.io.InputStream in = Files.newInputStream(xml.toPath())) {
            final String head = new String(in.readNBytes(8192), java.nio.charset.StandardCharsets.ISO_8859_1);
            return Pattern.compile("format\\s*=\\s*\"ims\"").matcher(head).find();
        } catch (final IOException | RuntimeException ex) {
            return false;
        }
    }

    /**
     * Builds a BDV XML sidecar for an Imaris file. The new sidecar is validated before it replaces
     * {@code xmlPath}, whose previous content (if any) is kept as {@code xmlPath + ".bak"}
     */
    private static SpimDataMinimal regenerateImsSidecar(final File ims, final String xmlPath)
            throws IOException, SpimDataException {
        final SpimDataMinimal spimData;
        try {
            spimData = Imaris.openIms(ims.getAbsolutePath());
        } catch (final RuntimeException e) {
            throw openFailure(e);
        }
        final File dir = ims.getAbsoluteFile().getParentFile();
        if (dir != null && !dir.canWrite()) {
            final String msg = (dir.exists()) ?
                    "Create the BDV XML file manually via Plugins > BigDataViewer > Create XML for Imaris file," +
                    " then use Bvv.open(\"/path/to/dataset.xml\")"
                    : "The path does not seem to exist.";
            throw new IllegalArgumentException("Cannot write to directory: " + dir.getAbsolutePath() + ". " + msg);
        }
        final Path target = Paths.get(xmlPath);
        final Path tmp = target.resolveSibling(target.getFileName() + ".new");
        try {
            new XmlIoSpimDataMinimal().save(spimData, tmp.toString());
            final String name = ims.getName();
            patchImsXml(tmp.toString(), name.substring(0, name.length() - 4));
            final SpimDataMinimal validated = lockImarisReads(loadXml(tmp.toString()));
            if (Files.exists(target))
                Files.move(target, target.resolveSibling(target.getFileName() + ".bak"),
                        StandardCopyOption.REPLACE_EXISTING);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            SNTUtils.log("BVV: created XML sidecar: " + xmlPath);
            return validated;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * Serializes all HDF5 reads of an Imaris-backed {@code spimData}. BDV's {@code HDF5AccessHack} only
     * synchronizes its byte reads: the short and float reads share a mutable hyperslab selection, so
     * concurrent cell loads (e.g., a parallel crop copy plus viewer fetcher threads) can return cells
     * holding data from the wrong chunk. The loader opens lazily and captures its array loader when an
     * image is first requested, so this must be called before any image is obtained from {@code spimData}.
     * Does nothing for other loaders, and leaves {@code spimData} untouched if reflection fails
     *
     * @param spimData the dataset (typically freshly opened)
     * @param <T>      the dataset type
     * @return {@code spimData}, for chaining
     * @throws IllegalArgumentException if the image loader of {@code spimData} cannot open its data
     */
    public static <T extends AbstractSpimData<?>> T lockImarisReads(final T spimData) {
        validateLoader(spimData);
        try {
            if (!(spimData.getSequenceDescription().getImgLoader() instanceof ImarisImageLoader<?, ?, ?> ims))
                return spimData;
            ims.getCacheControl(); // forces the lazy open()
            final Field accessField = ImarisImageLoader.class.getDeclaredField("hdf5Access");
            final Field loaderField = ImarisImageLoader.class.getDeclaredField("loader");
            accessField.setAccessible(true);
            loaderField.setAccessible(true);
            final IHDF5Access orig = (IHDF5Access) accessField.get(ims);
            if (orig == null || Proxy.isProxyClass(orig.getClass())) return spimData; // nothing to do, or done
            // Locking on orig itself also keeps the already synchronized byte reads mutually exclusive
            final IHDF5Access locked = (IHDF5Access) Proxy.newProxyInstance(IHDF5Access.class.getClassLoader(),
                    new Class<?>[]{IHDF5Access.class}, (proxy, method, args) -> {
                        synchronized (orig) {
                            try {
                                return method.invoke(orig, args);
                            } catch (final InvocationTargetException e) {
                                throw e.getCause();
                            }
                        }
                    });
            final Object oldLoader = loaderField.get(ims);
            final Object newLoader = oldLoader.getClass().getConstructor(IHDF5Access.class).newInstance(locked);
            accessField.set(ims, locked);
            loaderField.set(ims, newLoader);
            SNTUtils.log("Imaris: HDF5 reads are now serialized");
        } catch (final ReflectiveOperationException | RuntimeException e) {
            SNTUtils.log("Imaris: could not serialize HDF5 reads (" + e + "); concurrent reads may be unsafe");
        }
        return spimData;
    }
}
