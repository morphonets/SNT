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

import ij.*;
import ij.gui.ImageCanvas;
import ij.gui.ImageWindow;
import ij.gui.Roi;
import ij.io.Opener;
import ij.measure.Calibration;
import ij.plugin.*;
import ij.process.*;
import net.imagej.Dataset;
import net.imagej.ImgPlus;
import net.imagej.axis.Axes;
import net.imagej.axis.CalibratedAxis;
import net.imagej.axis.DefaultLinearAxis;
import net.imagej.ops.OpService;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.display.ColorTable;
import net.imglib2.img.Img;
import net.imglib2.img.array.ArrayImgFactory;
import net.imglib2.img.display.imagej.ImageJFunctions;
import net.imglib2.loops.LoopBuilder;
import net.imglib2.type.NativeType;
import net.imglib2.type.numeric.RealType;
import org.scijava.convert.ConvertService;
import sc.fiji.snt.Path;
import sc.fiji.snt.SNTUtils;
import sc.fiji.snt.Tree;
import sc.fiji.snt.analysis.RoiConverter;

import java.awt.*;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.image.BufferedImage;
import java.awt.image.IndexColorModel;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Objects;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Static utilities for handling and manipulation of {@link ImagePlus}s
 *
 * @author Tiago Ferreira
 *
 */
public class ImpUtils {

    static { net.imagej.patcher.LegacyInjector.preinit(); } // required for _every_ class that imports ij. classes

    private ImpUtils() {} // prevent class instantiation

    /** Creates ImgPlus axes from IJ1 Calibration */
    public static CalibratedAxis[] calibrationToAxes(final Calibration cal, final int numDimensions) {
        final CalibratedAxis[] axes = new CalibratedAxis[numDimensions];
        if (numDimensions >= 1) {
            axes[0] = new DefaultLinearAxis(Axes.X, cal.getUnit(), cal.pixelWidth);
        }
        if (numDimensions >= 2) {
            axes[1] = new DefaultLinearAxis(Axes.Y, cal.getUnit(), cal.pixelHeight);
        }
        if (numDimensions >= 3) {
            axes[2] = new DefaultLinearAxis(Axes.Z, cal.getUnit(), cal.pixelDepth);
        }
        return axes;
    }

    public static void removeIsolatedPixels(final ImagePlus binaryImp) {
        final ImageStack stack = binaryImp.getStack();
        for (int i = 1; i <= stack.getSize(); i++)
            ((ByteProcessor) stack.getProcessor(i)).erode(8, 0);
    }

    public static ImagePlus getMIP(final ImagePlus imp) {
        return getMIP(imp, 1, imp.getNSlices());
    }

    public static ImagePlus getMIP(final ImagePlus imp, final int startSlice, final int stopSlice) {
        final ImagePlus mip = ZProjector.run(imp, "max", startSlice, stopSlice);
        if (mip.getNChannels() == 1 && imp.getLuts().length > 0)
            mip.setLut(imp.getLuts()[0]);
        mip.copyScale(imp);
        new ContrastEnhancer().stretchHistogram(mip, 0.35);
        return mip;
    }

    public static ImagePlus getMIP(final Collection<ImagePlus> imps) {
        return getMIP(toStack(imps));
    }

    public static ImagePlus toStack(final Collection<ImagePlus> imps) {
        return ImagesToStack.run(imps.toArray(new ImagePlus[0]));
    }

    public static void convertTo32bit(final ImagePlus imp) throws IllegalArgumentException {
        if (imp.getBitDepth() == 32)
            return;
        if (imp.getNSlices() == 1)
            new ImageConverter(imp).convertToGray32();
        else
            new StackConverter(imp).convertToGray32();
    }

    public static void convertTo8bit(final ImagePlus imp) {
        if (imp.getType() != ImagePlus.GRAY8) {
            final boolean doScaling = ImageConverter.getDoScaling();
            ImageConverter.setDoScaling(true);
            new ImageConverter(imp).convertToGray8();
            ImageConverter.setDoScaling(doScaling);
        }
    }

    public static void convertTo16bit(final ImagePlus imp) {
        if (imp.getType() != ImagePlus.GRAY16) {
            final boolean doScaling = ImageConverter.getDoScaling();
            ImageConverter.setDoScaling(true);
            new ImageConverter(imp).convertToGray16();
            ImageConverter.setDoScaling(doScaling);
        }
    }

    public static ImagePlus convertRGBtoComposite(final ImagePlus imp) {
        if (imp.getType() == ImagePlus.COLOR_RGB) {
            final boolean isShowing = imp.isVisible();
            imp.hide();
            final ImagePlus res = CompositeConverter.makeComposite(imp);
            imp.flush();
            if (isShowing) res.show();
            return res;
        }
        return imp;
    }

    public static ImagePlus open(final File file) {
        return open(file, null);
    }

    public static ImagePlus open(final String filePathOrUrl) {
        return open(filePathOrUrl, null);
    }

    public static ImagePlus open(final File file, final String title) {
        return open(file.getAbsolutePath(), title);
    }

    public static ImagePlus open(final String filePathOrUrl, final String title) {
        final boolean redirecting = IJ.redirectingErrorMessages();
        IJ.redirectErrorMessages(true);
        final ImagePlus imp = IJ.openImage(filePathOrUrl);
        if (imp != null && title != null)
            imp.setTitle(title);
        IJ.redirectErrorMessages(redirecting);
        return imp;
    }

    /**
     * Saves the specified image.
     *
     * @param imp      The image to be saved
     * @param filePath The file path should end with ".tif", or one of the supported extensions (".jpg", ".zip", etc.)
     */
    public static void save(final ImagePlus imp, final String filePath) {
        final boolean redirecting = IJ.redirectingErrorMessages();
        IJ.redirectErrorMessages(true);
        IJ.save(imp, filePath);
        IJ.redirectErrorMessages(redirecting);
    }

    /**
     * Returns the file path of an image.
     * @param imp the image to be parsed
     * @return the absolute file path of the image or "unknown" if not known
     */
    public static String getFilePath(final ImagePlus imp) {
        return  (imp != null && (imp.getOriginalFileInfo() != null && imp.getOriginalFileInfo().directory != null))
                ? imp.getOriginalFileInfo().directory + imp.getOriginalFileInfo().fileName
                : "unknown";
    }
    public static boolean sameXYZDimensions(final ImagePlus imp1, final ImagePlus imp2) {
        return imp1.getWidth() == imp2.getWidth() && imp1.getHeight() == imp2.getHeight()
                && imp1.getNSlices() == imp2.getNSlices();
    }

    public static boolean sameCTDimensions(final ImagePlus imp1, final ImagePlus imp2) {
        return imp1.getNChannels() == imp2.getNChannels() && imp2.getNFrames() == imp1.getNFrames();
    }

    public static boolean sameCalibration(final ImagePlus imp1, final ImagePlus imp2) {
        return imp1.getCalibration().equals(imp2.getCalibration());
    }

    public static ImagePlus getFrame(final ImagePlus imp, final int frame) {
        imp.deleteRoi(); // will call saveRoi
        final ImagePlus extracted = new Duplicator().run(imp, 1, imp.getNChannels(), 1, imp.getNSlices(), frame, frame);
        extracted.setCalibration(imp.getCalibration());
        imp.restoreRoi();
        extracted.setRoi(imp.getRoi());
        extracted.setProp("extracted-frame", frame);
        return extracted;
    }

    public static ImagePlus getChannel(final ImagePlus imp, final int channel) {
        imp.deleteRoi(); // will call saveRoi
        final ImagePlus extracted = new Duplicator().run(imp, channel, channel, 1, imp.getNSlices(), 1, imp.getNFrames());
        extracted.setCalibration(imp.getCalibration());
        imp.restoreRoi();
        extracted.setRoi(imp.getRoi());
        extracted.setProp("extracted-channel", channel);
        return extracted;
    }

    /**
     * Returns a lightweight read-only view of a single channel as an ImageStack.
     * Unlike {@link #getChannel(ImagePlus, int)}, the returned stack shares the
     * underlying pixel arrays with the source image (no data copy), making it
     * suitable for read-only access on large multichannel images.
     *
     * @param imp     the source image
     * @param channel the 1-based channel index
     * @return the channel's ImageStack (shared pixel data)
     * @see #getChannel(ImagePlus, int) for an independent copy
     */
    public static ImageStack getChannelStack(final ImagePlus imp, final int channel) {
        return ChannelSplitter.getChannel(imp, channel);
    }

    public static ImagePlus getCT(final ImagePlus imp, final int channel, final int frame) {
        imp.deleteRoi(); // will call saveRoi
        final ImagePlus extracted = new Duplicator().run(imp, channel, channel, 1, imp.getNSlices(), frame, frame);
        extracted.setCalibration(imp.getCalibration());
        imp.restoreRoi();
        extracted.setRoi(imp.getRoi());
        extracted.setProp("extracted-channel", channel);
        extracted.setProp("extracted-frame", frame);
        return extracted;
    }

    public static void removeSlices(final ImageStack stack, Collection<String> labels) {
        for (int i = stack.size(); i >= 1; i--) {
            if (labels.contains(stack.getSliceLabel(i))) {
                stack.deleteSlice(i);
            }
        }
    }

    /**
     * Binarize an ImagePlus using lower and upper thresholds.
     * Pixels within [lower, upper] become 255 (white), others become 0 (black).
     *
     * @param imp   the image to be binarized
     * @param lower the lower threshold (inclusive)
     * @param upper the upper threshold (inclusive)
     * @throws IllegalArgumentException if image is not grayscale
     */
    public static void binarize(final ImagePlus imp, final double lower, final double upper) {
        if (imp instanceof CompositeImage || imp.getType() == ImagePlus.COLOR_RGB) {
            throw new IllegalArgumentException("Image is not grayscale");
        }

        final ImageStack oldStack = imp.getStack();
        final int width = oldStack.getWidth();
        final int height = oldStack.getHeight();
        final int nPixels = width * height;
        final ImageStack newStack = new ImageStack(width, height);

        for (int z = 1; z <= oldStack.getSize(); z++) {
            final Object pixels = oldStack.getProcessor(z).getPixels();
            final byte[] binary = new byte[nPixels];

            switch (pixels) {
                case byte[] p -> {
                    final int lo = (int) lower, hi = (int) upper;
                    for (int i = 0; i < nPixels; i++) {
                        int v = p[i] & 0xFF;
                        binary[i] = (v >= lo && v <= hi) ? (byte) 255 : 0;
                    }
                }
                case short[] p -> {
                    final int lo = (int) lower, hi = (int) upper;
                    for (int i = 0; i < nPixels; i++) {
                        int v = p[i] & 0xFFFF;
                        binary[i] = (v >= lo && v <= hi) ? (byte) 255 : 0;
                    }
                }
                case float[] p -> {
                    final float lo = (float) lower, hi = (float) upper;
                    for (int i = 0; i < nPixels; i++) {
                        binary[i] = (p[i] >= lo && p[i] <= hi) ? (byte) 255 : 0;
                    }
                }
                case null, default -> {
                    final ImageProcessor ip = oldStack.getProcessor(z);
                    for (int y = 0; y < height; y++) {
                        for (int x = 0; x < width; x++) {
                            final float v = ip.getPixelValue(x, y);
                            binary[y * width + x] = (v >= lower && v <= upper) ? (byte) 255 : 0;
                        }
                    }
                }
            }

            final String label = oldStack.getSliceLabel(z);
            newStack.addSlice(label, new ByteProcessor(width, height, binary));
        }
        imp.setStack(newStack); // updates the display
    }

    public static double[] getMinMax(final ImagePlus imp) {
        final ImageStatistics imgStats = imp.getStatistics(ImageStatistics.MIN_MAX);
        return new double[] { imgStats.min, imgStats.max };
    }

    public static List<String> getSliceLabels(final ImageStack stack) {
        final List<String> set = new ArrayList<>();
        for (int slice = 1; slice <= stack.size(); slice++) {
            final String label = stack.getSliceLabel(slice);
            if (label != null)
                set.add(label);
        }
        return set;
    }

    public static void setSliceLabels(final ImageStack stack, final String commonLabel) {
        for (int slice = 1; slice <= stack.size(); slice++) {
            stack.setSliceLabel(commonLabel, slice);
        }
    }

    public static Dataset toDataset(final ImagePlus imp) {
        final ConvertService convertService = SNTUtils.getContext().getService(ConvertService.class);
        return convertService.convert(imp, Dataset.class);
    }

    /* see net.imagej.legacy.translate.ColorTableHarmonizer */
    public static void applyColorTable(final ImagePlus imp, final ColorTable cTable) {
        final byte[] reds = new byte[256];
        final byte[] greens = new byte[256];
        final byte[] blues = new byte[256];
        for (int i = 0; i < 256; i++) {
            reds[i] = (byte) cTable.getResampled(ColorTable.RED, 256, i);
            greens[i] = (byte) cTable.getResampled(ColorTable.GREEN, 256, i);
            blues[i] = (byte) cTable.getResampled(ColorTable.BLUE, 256, i);
        }
        imp.setLut(new LUT(reds, greens, blues));
    }

    public static void setLut(final ImagePlus imp, final String lutName) {
        final IndexColorModel model = ij.plugin.LutLoader.getLut(lutName);
        if (model != null) {
            imp.getProcessor().setColorModel(model);
        } else {
            SNTUtils.error("LUT not found: " + lutName);
        }
    }

    public static ImagePlus create(final String title, final int width, final int height, final int depth,
                                   final int bitDepth) {
        return ij.IJ.createImage(title, width, height, depth, bitDepth);
    }

    public static boolean isBinary(final ImagePlus imp) {
        return imp != null && imp.getProcessor() != null && imp.getProcessor().isBinary();
    }

    public static boolean isVirtualStack(final ImagePlus imp) {
        return imp != null && imp.getStack() != null && imp.getStack().size() > 1 && imp.getStack().isVirtual();
    }

    public static ImagePlus combineSkeletons(final Collection<Tree> trees) {
        final List<ImagePlus> imps = new ArrayList<>(trees.size());
        final int[]  v = {1};
        trees.forEach( tree -> imps.add(tree.getSkeleton2D(v[0]++)));
        final ImagePlus imp = ImpUtils.getMIP(imps);
        imp.setTitle("Skeletonized Trees");
        ColorMaps.applyPlasma(imp, 128, false);
        return imp;
    }

    public static ImagePlus combineSkeletons(final Collection<Tree> trees, final boolean asMontage) {
        if (!asMontage) return combineSkeletons(trees);
        final List<ImagePlus> imps = new ArrayList<>(trees.size());
        trees.forEach( tree -> imps.add(tree.getSkeleton2D()));
        ImagePlus imp = ImagesToStack.run(imps.toArray(new ImagePlus[0]));
        int gridCols, gridRows;
        if (trees.size() < 11) {
            gridCols = trees.size();
            gridRows = 1;
        } else {
            gridCols = (int)Math.sqrt(trees.size());
            gridRows = gridCols;
            int n = trees.size() - gridCols*gridRows;
            if (n>0) gridCols += (int)Math.ceil((double)n/gridRows);
        }
        imp = new MontageMaker().makeMontage2(imp, gridCols, gridRows, 1, 1, trees.size(), 1, 0, true);
        imp.setTitle("Skeletonized Trees");
        return imp;
    }

    /**
     * Retrieves an ImagePlus from the system clipboard
     *
     * @param asMultiChannel if true and clipboard contains RGB data image is returned as composite (RGB/8-bit grayscale otherwise)
     * @return the image stored in the system clipboard or null if no image found
     */
    public static ImagePlus getSystemClipboard(final boolean asMultiChannel) {
        try {
            final Clipboard clipboard = Toolkit.getDefaultToolkit().getSystemClipboard();
            final Transferable transferable = clipboard.getContents(null);
            if (transferable != null && transferable.isDataFlavorSupported(DataFlavor.imageFlavor)) {
                final Image img = (Image) transferable.getTransferData(DataFlavor.imageFlavor);
                final int width = img.getWidth(null);
                final int height = img.getHeight(null);
                final BufferedImage bi = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
                final Graphics g = bi.createGraphics();
                g.drawImage(img, 0, 0, null);
                g.dispose();
                final ImagePlus result = new ImagePlus("Clipboard", bi);
                final boolean isGray = isGrayscale(bi, width, height);
                if (isGray) convertTo8bit(result);
                return (asMultiChannel && !isGray) ? convertRGBtoComposite(result) : result;
            }
        } catch (final Throwable e) {
            SNTUtils.error("No image in clipboard", e);
        }
        return null;
    }

    /**
     * Paints a Swing/AWT component into an image. The painting is performed on the Event Dispatch Thread.
     *
     * @param component the component to be painted
     * @return the painted image, or {@code null} if the component is null, has no size, or could not be painted
     */
    public static BufferedImage paintToBufferedImage(final Component component) {
        if (component == null) return null;
        final int w = component.getWidth();
        final int h = component.getHeight();
        if (w <= 0 || h <= 0) return null;
        final BufferedImage bi = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        final Runnable paint = () -> component.paint(bi.getGraphics());
        try {
            if (javax.swing.SwingUtilities.isEventDispatchThread()) paint.run();
            else javax.swing.SwingUtilities.invokeAndWait(paint);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (final java.lang.reflect.InvocationTargetException | RuntimeException e) {
            SNTUtils.log("Painting of " + component.getClass().getSimpleName() + " failed: " + e);
            return null;
        }
        return bi;
    }

    /**
     * Paints a Swing/AWT component into an {@link ImagePlus} (RGB). See {@link #paintToBufferedImage(Component)}.
     *
     * @param title     the title of the returned image
     * @param component the component to be painted
     * @return the image, or {@code null} if the component could not be painted
     */
    public static ImagePlus fromComponent(final String title, final Component component) {
        final BufferedImage bi = paintToBufferedImage(component);
        return (bi == null) ? null : fromBufferedImage(title, bi);
    }

    public static ImagePlus fromBufferedImage(final String title, final BufferedImage image) {
        return new ImagePlus(title, new ij.process.ColorProcessor(image));
    }

    private static boolean isGrayscale(final BufferedImage image, final int width, final int height) {
        for (int i = 0; i < width; i++) { // https://stackoverflow.com/a/36173328
            for (int j = 0; j < height; j++) {
                final int pixel = image.getRGB(i, j);
                final int red = (pixel >> 16) & 0xff;
                final int green = (pixel >> 8) & 0xff;
                if (red != green || green != ((pixel) & 0xff)) return false;
            }
        }
        return true;
    }

    /**
     * Returns one of the demo images bundled with SNT image associated with the
     * demo (fractal) tree.
     *
     * @param img a string describing the type of demo image. Options include:
     *            'fractal' for the L-system toy neuron; 'ddaC' for the C4 ddaC
     *            drosophila neuron (demo image initially distributed with the Sholl
     *            plugin); 'OP1'/'OP_1' for the DIADEM OP_1 dataset; 'cil701', 'cil810',
     *            or 'ci41458' for the respective Cell Image Library entries, 'microglia'
     *            for a MIP of tiled microglia cells in the mouse retina, and
     *            'binary timelapse' for a small 4-frame sequence of neurite growth
     * @return the demo image, or null if data could not be retrieved
     */
    public static ImagePlus demo(final String img) {
        if (img == null)
            throw new IllegalArgumentException("demoImage(): argument cannot be null");
        final String nImg = img.toLowerCase().trim();
        if (nImg.contains("fractal") || nImg.contains("tree")) {
            return demoImageInternal("tests/TreeV.tif", "TreeV.tif");
        } else if (nImg.contains("dda") || nImg.contains("c4") || nImg.contains("sholl")) {
            return demoImageInternal("tests/ddaC.tif", "Drosophila_ddaC_Neuron.tif");
        } else if (nImg.contains("op")) {
            return open("https://github.com/morphonets/SNT/raw/0b3451b8e62464a270c9aab372b4f651c4cf9af7/src/test/resources/OP_1.tif", null);
        } else if (nImg.equalsIgnoreCase("rat_hippocampal_neuron") || (nImg.contains("hip") && nImg.contains("multichannel"))) {
            return open("https://wsr.imagej.net/images/Rat_Hippocampal_Neuron.zip", null);
        } else if (nImg.contains("4d") || nImg.contains("701")) {
            return cil701();
        } else if (nImg.contains("microglia")) {
            return open("https://raw.githubusercontent.com/morphonets/misc/197b86f2b0fb249d702baa442c0168fbbcc3ebfb/dataset-demos/microglia-retina.tif.zip", null);
        } else if (nImg.contains("brainbow") || nImg.contains("458")) {
            return ci41458();
        } else if (nImg.contains("multipolar") || nImg.contains("810")) {
            return cil810();
        } else if (nImg.contains("timelapse")) {
            return (!nImg.contains("binary")) ? cil701()
                    : open("https://github.com/morphonets/misc/raw/00369266e14f1a1ff333f99f0f72ef64077270da/dataset-demos/timelapse-binary-demo.zip", null);
        }
        throw new IllegalArgumentException("Not a recognized demoImage argument: " + img);
    }

    public static ImagePlus getCurrentImage() {
        // FIXME: Requiring LegacyService() to access the current image is problematic due to
        // initialization problems in SNTService and SNTUtils, so I'll use this as a workaround
        return ij.WindowManager.getCurrentImage();
    }

    /**
     * @return the Image current magnification. A value between 0.0139 (1.4%), and 32 (3200%) or -1, if the zoom factor
     * could not be assessed.
     */
    public static double getMagnification(final ImagePlus imp) {
        final ImageCanvas canvas = imp.getCanvas();
        if (canvas == null) return -1;
        return canvas.getMagnification();
    }

    public static void zoomTo(final ImagePlus imp, final double zoomMagnification, final int x, final int y) {
        final ImageCanvas canvas = imp.getCanvas();
        if (canvas == null) return;

        // Save window and canvas size
        final ImageWindow win = imp.getWindow();
        final Dimension windowSize = (win != null) ? win.getSize() : null;
        final Dimension canvasSize = canvas.getSize();

        final double currentMag = canvas.getMagnification();
        if (currentMag < zoomMagnification) {
            // Zoom in on location
            Zoom.set(imp, zoomMagnification, x, y);
        } else if (canvas.getSrcRect().width < imp.getWidth() || canvas.getSrcRect().height < imp.getHeight()) {
            // Image is already zoomed in - just pan to location
            Zoom.set(imp, currentMag, x, y);
        }

        // Restore window size if it shrank
        if (win != null && windowSize != null) {
            final Dimension newSize = win.getSize();
            if (newSize.width < windowSize.width || newSize.height < windowSize.height) {
                win.setSize(windowSize);
                canvas.setSize(canvasSize);

                // Manually set source rectangle to center on point
                final double mag = canvas.getMagnification();
                int srcWidth = (int) (canvasSize.width / mag);
                int srcHeight = (int) (canvasSize.height / mag);
                int srcX = x - srcWidth / 2;
                int srcY = y - srcHeight / 2;

                // Clamp to image bounds
                srcX = Math.clamp(srcX, 0, imp.getWidth() - srcWidth);
                srcY = Math.clamp(srcY, 0, imp.getHeight() - srcHeight);

                Rectangle newSrcRect = new Rectangle(srcX, srcY, srcWidth, srcHeight);
                canvas.setSourceRect(newSrcRect);
                canvas.setMagnification(mag);
                canvas.repaint();
                imp.updateAndDraw();
            }
        }
    }

    /**
     * Zooms the image canvas to a specific location on a path, correctly accounting
     * for the path's {@link Path#getCanvasOffset() canvas offset}. Also sets the
     * image position to the appropriate Z-slice.
     *
     * @param imp             the ImagePlus whose canvas should be adjusted
     * @param zoomMagnification the target zoom level (e.g., 6.0 for 600%)
     * @param location        the spatial location to center on (in calibrated coordinates)
     * @param path            the path that provides canvas offset context (may be {@code null})
     */
    public static void zoomTo(final ImagePlus imp, final double zoomMagnification,
                              final PointInImage location, final Path path) {
        if (imp == null || location == null) return;
        if (location.onPath != null) {
            zoomToPointInCanvas(imp, zoomMagnification, location.getUnscaledPoint());
        } else if (path != null) {
            final PointInImage loc = location.clone();
            loc.onPath = path;
            zoomToPointInCanvas(imp, zoomMagnification, loc.getUnscaledPoint());
        } else {
            final Calibration cal = imp.getCalibration();
            final int px = (int) (cal.getRawX(location.x));
            final int py = (int) (cal.getRawY(location.y));
            final int pz = (int) (cal.getRawZ(location.z));
            imp.setPosition(imp.getC(), pz + 1, imp.getT());
            zoomTo(imp, zoomMagnification, px, py);
        }
    }

    private static void zoomToPointInCanvas(final ImagePlus imp, final double zoomMagnification, final PointInCanvas pic) {
        imp.setPosition(imp.getC(), (int) pic.z + 1, imp.getT());
        zoomTo(imp, zoomMagnification, (int) pic.x, (int) pic.y);
    }

    /**
     * Zooms the image canvas to optimally display the specified paths in the XY plane.
     * <p>
     * This is a convenience method equivalent to calling
     * {@link #zoomTo(ImagePlus, Collection, int)} with {@code RoiConverter.XY_PLANE}.
     *
     * @param imp   the ImagePlus whose canvas should be adjusted
     * @param paths the collection of paths to zoom to
     * @return the resulting magnification level, or 0 if no zoom was performed
     * @see #zoomTo(ImagePlus, Collection, int)
     */
    public static double zoomTo(final ImagePlus imp, final Collection<Path> paths) {
        return zoomTo(imp, paths, RoiConverter.XY_PLANE);
    }

    /**
     * Zooms the image canvas to optimally display the specified paths in the given plane.
     * <p>
     * The zoom behavior depends on the relationship between the paths' bounding box
     * and the current visible area:
     * <ul>
     *   <li><b>Zoom in:</b> When the bounding box is fully visible but occupies less than
     *       25% of the visible area, the view zooms in to better frame the paths.</li>
     *   <li><b>Zoom out:</b> When the bounding box extends beyond the visible area
     *       (paths partially or fully outside view), the view zooms out to show all paths.</li>
     *   <li><b>No change (but re-center):</b> When the bounding box already fills more than
     *       25% of the visible area, no zoom adjustment is made but the view is centered
     *       on the bounding box.</li>
     * </ul>
     *
     * @param imp   the ImagePlus whose canvas should be adjusted
     * @param paths the collection of paths to zoom to
     * @param plane the viewing plane (RoiConverter.XY_PLANE, ZY_PLANE, or XZ_PLANE)
     * @return the resulting magnification level, or 0 if no zoom was performed
     *         (e.g., canvas is null)
     */
    public static double zoomTo(final ImagePlus imp, final Collection<Path> paths, final int plane) {
        final ImageCanvas canvas = imp.getCanvas();
        if (canvas == null) return 0;

        final Roi existingRoi = imp.getRoi();
        final Roi zoomRoi = RoiConverter.get2DBoundingBox(paths, plane);
        final Rectangle roiBounds = zoomRoi.getBounds();
        final Rectangle visibleRect = canvas.getSrcRect();
        final double currentMag = canvas.getMagnification();

        // Get window and canvas size - this is what we want to preserve
        final ImageWindow win = imp.getWindow();
        final Dimension windowSize = (win != null) ? win.getSize() : null;
        final Dimension canvasSize = canvas.getSize();

        // Calculate bounding box center
        final int centerX = roiBounds.x + roiBounds.width / 2;
        final int centerY = roiBounds.y + roiBounds.height / 2;

        final boolean contained = visibleRect.contains(roiBounds);

        double resultMag;

        if (contained) {
            // ROI is fully visible - check if we should zoom in or just center
            double roiArea = roiBounds.getWidth() * roiBounds.getHeight();
            double visibleArea = visibleRect.getWidth() * visibleRect.getHeight();
            double fillRatio = roiArea / visibleArea;

            if (fillRatio < 0.25) {
                // ROI is very small in view - zoom in to frame it better
                imp.setRoi(zoomRoi);
                Zoom.toSelection(imp);
                imp.setRoi(existingRoi);
                final double newMag = canvas.getMagnification();
                // But never zoom out
                if (newMag < currentMag) {
                    Zoom.set(imp, currentMag, centerX, centerY);
                    resultMag = currentMag;
                } else {
                    resultMag = newMag;
                }
            } else {
                // ROI fills enough of the view - just center without zooming
                Zoom.set(imp, currentMag, centerX, centerY);
                resultMag = currentMag;
            }
        } else {
            // ROI extends beyond visible area - calculate minimum zoom to fit it
            int canvasScreenWidth = canvasSize.width;
            int canvasScreenHeight = canvasSize.height;

            // Magnification needed to fit ROI in canvas (with a small margin)
            final double margin = 0.95;
            double magToFit = Math.min(
                    (canvasScreenWidth * margin) / roiBounds.width,
                    (canvasScreenHeight * margin) / roiBounds.height
            );

            // Apply zoom
            Zoom.set(imp, magToFit, centerX, centerY);
            resultMag = canvas.getMagnification();

            // Restore window size if it shrank
            if (win != null && windowSize != null) {
                final Dimension newWinSize = win.getSize();
                if (newWinSize.width < windowSize.width || newWinSize.height < windowSize.height) {
                    win.setSize(windowSize);
                    canvas.setSize(canvasSize);

                    // Manually set source rectangle to center on ROI
                    int srcWidth = (int) (canvasSize.width / resultMag);
                    int srcHeight = (int) (canvasSize.height / resultMag);
                    int srcX = centerX - srcWidth / 2;
                    int srcY = centerY - srcHeight / 2;

                    // Clamp to image bounds
                    srcX = Math.clamp(srcX, 0, imp.getWidth() - srcWidth);
                    srcY = Math.clamp(srcY, 0, imp.getHeight() - srcHeight);

                    Rectangle newSrcRect = new Rectangle(srcX, srcY, srcWidth, srcHeight);
                    canvas.setSourceRect(newSrcRect);
                    canvas.setMagnification(resultMag);
                    canvas.repaint();
                    imp.updateAndDraw();
                }
            }
        }

        return resultMag;
    }

    /**
     * Zooms the image canvas to the specified magnification level, centered on the
     * bounding box of the given paths.
     *
     * @param imp       the ImagePlus whose canvas should be adjusted
     * @param zoomLevel the exact magnification level to apply
     * @param paths     the collection of paths to center on
     * @param plane     the viewing plane (RoiConverter.XY_PLANE, ZY_PLANE, or XZ_PLANE)
     */
    public static void zoomTo(final ImagePlus imp, final double zoomLevel, final Collection<Path> paths, final int plane) {
        final ImageCanvas canvas = imp.getCanvas();
        if (canvas == null) return;

        // Save window and canvas size
        final ImageWindow win = imp.getWindow();
        final Dimension windowSize = (win != null) ? win.getSize() : null;
        final Dimension canvasSize = canvas.getSize();

        final Roi zoomRoi = RoiConverter.get2DBoundingBox(paths, plane);
        final Rectangle roiBounds = zoomRoi.getBounds();
        final int centerX = roiBounds.x + roiBounds.width / 2;
        final int centerY = roiBounds.y + roiBounds.height / 2;

        Zoom.set(imp, zoomLevel, centerX, centerY);

        // Restore window size if it shrank
        if (win != null && windowSize != null) {
            final Dimension newSize = win.getSize();
            if (newSize.width < windowSize.width || newSize.height < windowSize.height) {
                win.setSize(windowSize);
                canvas.setSize(canvasSize);

                // Manually set source rectangle to center on ROI
                int srcWidth = (int) (canvasSize.width / zoomLevel);
                int srcHeight = (int) (canvasSize.height / zoomLevel);
                int srcX = centerX - srcWidth / 2;
                int srcY = centerY - srcHeight / 2;

                // Clamp to image bounds
                srcX = Math.clamp(srcX, 0, imp.getWidth() - srcWidth);
                srcY = Math.clamp(srcY, 0, imp.getHeight() - srcHeight);

                Rectangle newSrcRect = new Rectangle(srcX, srcY, srcWidth, srcHeight);
                canvas.setSourceRect(newSrcRect);
                canvas.setMagnification(zoomLevel);
                canvas.repaint();
                imp.updateAndDraw();
            }
        }
    }

    /**
     * Checks if a given point (in image coordinates) is currently visible in an image
     *
     * @param imp the ImagePlus to check
     * @param x the x coordinate in image pixels
     * @param y the y coordinate in image pixels
     * @return true if the point is visible in the current view, false otherwise
     */
    public static boolean isPointVisible(final ImagePlus imp, final int x, final int y) {
        final ImageCanvas canvas = imp.getCanvas();
        if (canvas == null) return false;
        // Get the current view bounds in image coordinates. Check if the point is within the visible rectangle
        return canvas.getSrcRect().contains(x, y);
    }

    public static double nextZoomLevel(final double level) {
        return ImageCanvas.getHigherZoomLevel(level);
    }

    public static double previousZoomLevel(final double level) {
        return ImageCanvas.getLowerZoomLevel(level);
    }

    public static String imageTypeToString(final int type) {
        return switch (type) {
            case ImagePlus.GRAY8 -> "GRAY8 (8-bit grayscale (unsigned))";
            case ImagePlus.GRAY16 -> "GRAY16 (16-bit grayscale (unsigned))";
            case ImagePlus.GRAY32 -> "GRAY32 (32-bit floating-point grayscale)";
            case ImagePlus.COLOR_256 -> "COLOR_256 (8-bit indexed color)";
            case ImagePlus.COLOR_RGB -> "COLOR_RGB (32-bit RGB color)";
            default -> "Unknown (value: " + type + ")";
        };
    }

    /**
     * Converts the specified image into ascii art.
     *
     * @param imp The image to be converted to ascii art
     * @param dilate whether the image should be dilated before conversion. Ignored if image is not binary
     * @param width Desired width for the ascii art. Set it to -1 to use image width
     * @param height Desired height for the ascii art. Set it to -1 to use image height
     * @return ascii art
     */
    public static String ascii(final ImagePlus imp, final boolean dilate, final int width, final int height) {
        final ImagePlus imp2 = (imp.getNSlices() > 1) ? getMIP(imp) : imp;
        if (imp2.getProcessor() instanceof ByteProcessor bp && (dilate || imp.getProperty("skel") != null))
            bp.dilate(1, 0);
        final int w = (width > 0) ? width : imp2.getWidth();
        final int h = (height > 0) ? height : imp2.getHeight();
        imp2.setProcessor(imp2.getProcessor().resize(w, h));
        return SNTUtils.getContext().getService(OpService.class).image().ascii(ImgUtils.getCtSlice(imp2).view());
    }

    /**
     * Converts the specified image into an easy displayable form, i.e., a non-composite 2D image
     * If the image is a timelapse, only the first frame is considered; if 3D, a MIP is retrieved;
     * if multichannel, an RGB version is obtained. The image is flattened if its Overlay has ROIs.
     *
     * @param imp The image to be converted
     * @param frame The frame to be considered (ignored if image is not a timelapse)
     * @return a 2D 'flattened' version of the image
     */
    public static ImagePlus convertToSimple2D(final ImagePlus imp, final int frame) {
        ImagePlus imp2;
        // Handle time series
        if (imp.getNFrames() > 1) {
            final int f = Math.max(1, Math.min(frame, imp.getNFrames()));
            imp2 = new Duplicator().run(imp, 1, imp.getNChannels(), 1, imp.getNSlices(), f, f);
            if (imp2.getNSlices() > 1)
                imp2 = getMIP(imp2);
        }
        // Handle Z-stacks
        else if (imp.getNSlices() > 1) {
            imp2 = getMIP(imp);
        }
        // Single slice image
        else {
            imp2 = imp;
        }
        // Convert composite to RGB
        if (imp2 instanceof CompositeImage) {
            new ImageConverter(imp2).convertToRGB();
        }
        // Flatten overlay if present
        if (imp.getOverlay() != null && imp.getOverlay().size() > 1) {
            imp2.setOverlay(imp.getOverlay());
            imp2 = imp2.flatten();
        }
        return imp2;
    }

    /**
     * Crops the image around non-background values. Does nothing if the image does not have
     * non-background values.
     *
     * @param imp             The image to be cropped
     * @param backgroundValue the background value typically 'black': 0 for 8-/16bit, 0x000000 for RGB,
     *                        or white (255 for 8-bit, 65535 for 16-bir, 0xFFFFFF for RGB)
     */
    public static void crop(final ImagePlus imp, final Number backgroundValue) {
        final Roi cropRoi = getForegroundRect(imp, backgroundValue);
        if (cropRoi != null) {
            final Roi existingRoi = imp.getRoi();
            imp.setRoi(cropRoi);
            imp.setStack(imp.crop().getStack());
            imp.setRoi(existingRoi);
        }
    }

    /**
     * Rotates an image 90 degrees.
     * @param imp the image to be rotated
     * @param direction either 'left' or 'right'
     */
    public static void rotate90(final ImagePlus imp, final String direction) {
        switch(direction.toLowerCase()) {
            case "left" -> ij.IJ.run(imp, "Rotate 90 Degrees Left", "");
            case "right" -> ij.IJ.run(imp, "Rotate 90 Degrees Right", "");
        }
    }

    /**
     * Returns the cropping rectangle around non-background values, considering
     * all slices of the stack.
     *
     * @param imp             The image to be parsed
     * @param backgroundValue the background value typically 'black': 0, or white (255 for 8-bit/RGB,
     *                        or 65535 for 16-bit)
     * @return the rectangular ROI defining non-background bounds, or null if all pixels are background
     */
    public static Roi getForegroundRect(final ImagePlus imp, final Number backgroundValue) {
        final ImageStack stack = imp.getStack();
        final int w = imp.getWidth(), h = imp.getHeight();
        int minX = w, maxX = 0, minY = h, maxY = 0;
        final boolean isFloat = imp.getType() == ImagePlus.GRAY32;
        final float bgFloat = backgroundValue.floatValue();
        final int bgInt = backgroundValue.intValue();
        for (int z = 1; z <= stack.size(); z++) {
            final ImageProcessor ip = stack.getProcessor(z);
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    final boolean fg = isFloat
                            ? Math.abs(ip.getPixelValue(x, y) - bgFloat) > 0.0001f
                            : ip.getPixelValue(x, y) != bgInt;
                    if (fg) {
                        if (x < minX) minX = x;
                        if (x > maxX) maxX = x;
                        if (y < minY) minY = y;
                        if (y > maxY) maxY = y;
                    }
                }
            }
        }
        // Return null if all pixels were background
        return (minX > maxX) ? null : new Roi(minX, minY, maxX - minX + 1, maxY - minY + 1);
    }

    public static void invertLut(final ImagePlus imp) {
        if (imp.getType() == ImagePlus.COLOR_RGB) {
            return;
        }
        if (imp.isComposite()) {
            final CompositeImage ci = (CompositeImage)imp;
            final LUT lut = ci.getChannelLut();
            if (lut!=null) ci.setChannelLut(lut.createInvertedLut());
        } else {
            final ImageProcessor ip = imp.getProcessor();
            ip.invertLut();
            if (imp.getStackSize()>1) imp.getStack().setColorModel(ip.getColorModel());
        }
        imp.updateAndRepaintWindow();
    }

    private static ImagePlus demoImageInternal(final String path, final String displayTitle) {
        ClassLoader classLoader = Thread.currentThread().getContextClassLoader();
        classLoader = (classLoader != null) ? classLoader : ImpUtils.class.getClassLoader();
        final InputStream is = classLoader.getResourceAsStream(path);
        final boolean redirecting = IJ.redirectingErrorMessages();
        IJ.redirectErrorMessages(true);
        final ImagePlus imp = new Opener().openTiff(is, displayTitle);
        IJ.redirectErrorMessages(redirecting);
        return imp;
    }

    private static ImagePlus cil810() {
        ImagePlus imp = IJ.openImage("https://cildata.crbs.ucsd.edu/media/images/810/810.tif");
        if (imp != null) {
            imp.setDimensions(imp.getNSlices(), 1, 1);
            imp.getStack().setSliceLabel("N-cadherin", 1);
            imp.getStack().setSliceLabel("V-glut 1/2", 2);
            imp.getStack().setSliceLabel("NMDAR", 3);
            imp.getCalibration().setUnit("um");
            imp.getCalibration().pixelWidth = 0.113;
            imp.getCalibration().pixelHeight = 0.113;
            imp.setTitle("CIL_Dataset_#810.tif");
            imp = new ij.CompositeImage(imp, ij.CompositeImage.COMPOSITE);
        }
        return imp;
    }

    private static ImagePlus cil701() {
        final ImagePlus imp = open("https://cildata.crbs.ucsd.edu/media/images/701/701.tif", null);
        if (imp != null) {
            imp.setDimensions(1, 1, imp.getNSlices());
            imp.getCalibration().setUnit("um");
            imp.getCalibration().pixelWidth = 0.169;
            imp.getCalibration().pixelHeight = 0.169;
            imp.getCalibration().frameInterval = 3000;
            imp.getCalibration().setTimeUnit("s");
            imp.setTitle("CIL_Dataset_#701.tif");
        }
        return imp;
    }

    private static ImagePlus ci41458() {
        ImagePlus imp = IJ.openImage("https://cildata.crbs.ucsd.edu/media/images/41458/41458.tif");
        if (imp != null) {
            if (!imp.isComposite()) imp = new ij.CompositeImage(imp, ij.CompositeImage.COMPOSITE);
            imp.setTitle("CIL_Dataset_#41458.tif");
        }
        return imp;
    }

    /**
     * Convert an ImagePlus to an ImgPlus with calibration and origin metadata.
     * <p>
     * Creates an ImgPlus with proper axis types (X, Y, Z, Channel, Time) and
     * transfers calibration including pixel sizes, units, and origin offsets.
     * </p>
     *
     * @param imp the source ImagePlus
     * @return ImgPlus with calibrated axes
     */
    public static <T extends RealType<T> & NativeType<T>> ImgPlus<T> toImgPlus(final ImagePlus imp) {
        // Wrap ImagePlus as RAI
        final RandomAccessibleInterval<T> rai = ImageJFunctions.wrapReal(imp);

        // Create contiguous copy to avoid virtual stack issues
        final Img<T> img = copyToArrayImg(rai);

        // Build axes from calibration
        final Calibration cal = imp.getCalibration();
        final String unit = cal.getUnit();
        final List<CalibratedAxis> axes = new ArrayList<>();

        // ImageJFunctions.wrap() produces XY(C)(Z)(T) order for ImagePlus
        // but actual order depends on ImagePlus dimensions
        final int nChannels = imp.getNChannels();
        final int nSlices = imp.getNSlices();
        final int nFrames = imp.getNFrames();

        // X axis (always present)
        axes.add(new DefaultLinearAxis(Axes.X, unit, cal.pixelWidth, cal.xOrigin));

        // Y axis (always present)
        axes.add(new DefaultLinearAxis(Axes.Y, unit, cal.pixelHeight, cal.yOrigin));

        // Remaining axes depend on stack organization
        // ImageJFunctions wraps as [X, Y, ...] where ... follows IJ's dimension order
        if (nChannels > 1 && nSlices == 1 && nFrames == 1) {
            // Just channels
            axes.add(new DefaultLinearAxis(Axes.CHANNEL, "channel", 1.0, 0));
        } else if (nChannels == 1 && nSlices > 1 && nFrames == 1) {
            // Just Z
            axes.add(new DefaultLinearAxis(Axes.Z, unit, cal.pixelDepth, cal.zOrigin));
        } else if (nChannels == 1 && nSlices == 1 && nFrames > 1) {
            // Just time
            axes.add(new DefaultLinearAxis(Axes.TIME, cal.getTimeUnit(), cal.frameInterval, 0));
        } else if (nChannels > 1 || nSlices > 1 || nFrames > 1) {
            // Multiple dimensions - ImageJ orders as XYCZT
            if (nChannels > 1) {
                axes.add(new DefaultLinearAxis(Axes.CHANNEL, "channel", 1.0, 0));
            }
            if (nSlices > 1) {
                axes.add(new DefaultLinearAxis(Axes.Z, unit, cal.pixelDepth, cal.zOrigin));
            }
            if (nFrames > 1) {
                axes.add(new DefaultLinearAxis(Axes.TIME, cal.getTimeUnit(), cal.frameInterval, 0));
            }
        }

        // Create ImgPlus with axes
        return new ImgPlus<>(img,
                imp.getTitle() == null ? "image" : imp.getTitle(),
                axes.toArray(new CalibratedAxis[0]));
    }

    /**
     * Convert an ImagePlus to a 3D (XYZ) ImgPlus, extracting a single channel/frame if needed.
     * <p>
     * Useful for analysis that expects simple 3D images without channel/time dimensions.
     * </p>
     *
     * @param imp     the source ImagePlus
     * @param channel channel to extract (1-based), ignored if single channel
     * @param frame   frame to extract (1-based), ignored if single frame
     * @return 3D ImgPlus with X, Y, Z axes
     */
    public static <T extends RealType<T> & NativeType<T>> ImgPlus<T> toImgPlus3D(
            final ImagePlus imp,
            final int channel,
            final int frame) {
        // Extract single channel/frame if needed
        ImagePlus imp3D = imp;
        if (imp.getNChannels() > 1 || imp.getNFrames() > 1) {
            final int c = Math.max(1, Math.min(channel, imp.getNChannels()));
            final int f = Math.max(1, Math.min(frame, imp.getNFrames()));
            imp3D = new Duplicator().run(imp, c, c, 1, imp.getNSlices(), f, f);
            imp3D.setCalibration(imp.getCalibration());
        }
        return toImgPlus(imp3D);
    }

    private static <T extends RealType<T> & NativeType<T>> Img<T> copyToArrayImg(final RandomAccessibleInterval<T> rai) {
        final ArrayImgFactory<T> factory = new ArrayImgFactory<>(rai.getType());
        final Img<T> copy = factory.create(rai);
        LoopBuilder.setImages(rai, copy).forEachPixel((src, dst) -> dst.set(src));
        return copy;
    }

    // Identity-keyed (ImagePlus does not override equals()/hashCode(), so default Object identity applies) and
    // weakly-held: once nothing else references a tagged ImagePlus (e.g. after it is closed and superseded), the entry
    // is reclaimed by the GC on its own, so these registries never need to be reset wholesale during normal operation.
    // clearAllTags() below is only a safety net for session teardown (SNT#dispose()/SNTService#dispose()), and
    // forgetTags(ImagePlus) lets a caller (e.g. SNTUI's ImageListener) drop an entry deterministically as soon as it is
    // closed. Previously these tags were stored via imp.setProperty("Info", ...)/imp.getInfoProperty(), which turned
    // out not to be durable across an image's lifetime (somehow the property could read back null well before the image
    // was closed, and could not be intercepted by IJ's ImageListener)
    private static final Set<ImagePlus> MATERIALIZED_CROP_TAGS = Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<ImagePlus> DISPLAY_CANVAS_TAGS = Collections.newSetFromMap(new WeakHashMap<>());

    /**
     * Used by SNT to tag an eagerly-materialized pixel crop of a streamed volume as such.
     * @param imp the image to be tagged
     */
    public  static void setIsMaterializedCrop(final ImagePlus imp) {
        if (imp != null) MATERIALIZED_CROP_TAGS.add(imp);
    }

    /**
     * Checks whether an image is a materialized crop of a streamed volume.
     * @param imp the image to be checked
     * @return true if {@link setIsMaterializedCrop(ImagePlus)} was previous called on {@code imp}
     */
    public static boolean isMaterializedCrop(final ImagePlus imp) {
        return imp != null && MATERIALIZED_CROP_TAGS.contains(imp);
    }
    private static final String CROP_VERSION_KEY = "snt.crop.version";
    private static final String CROP_VOXEL_MIN_KEY = "snt.crop.voxelMin";
    private static final String CROP_CHANNEL_KEY = "snt.crop.channel";
    private static final String CROP_FRAME_KEY = "snt.crop.frame";
    private static final String CROP_LEVEL_KEY = "snt.crop.level";
    private static final String CROP_DOWNSAMPLING_KEY = "snt.crop.downsampling";
    private static final String CROP_VERSION = "1";
    // Only written for crops of a resolution level other than 0, so that SNT versions that are unaware of
    // levels reject (and do not misplace) such crops
    private static final String CROP_VERSION_LEVELS = "2";

    /**
     * The position of a materialized crop in the streamed source it was read from.
     *
     * @param voxelMin    the minimum voxel index of the crop in the grid of the resolution level it was read from
     *                    (x, y, z)
     * @param channel     the (1-based) source channel
     * @param frame       the (1-based) source frame
     * @param level       the resolution level the crop was read from (0 is full resolution)
     * @param downsampling how much coarser that level is than full resolution, along each axis (x, y, z). All 1
     *                    for level 0
     */
    public record CropMetadata(long[] voxelMin, int channel, int frame, int level, double[] downsampling) {

        /**
         * The grid of the whole volume at a resolution level (the origin being the first voxel), e.g., as the
         * target of {@link sc.fiji.snt.analysis.RoiConverter#scale(Roi, CropMetadata, CropMetadata)}
         *
         * @param level        the resolution level (0 is full resolution)
         * @param downsampling how much coarser that level is than full resolution, along each axis (x, y, z)
         * @return the metadata
         */
        public static CropMetadata ofLevel(final int level, final double[] downsampling) {
            return new CropMetadata(new long[3], 1, 1, level, downsampling.clone());
        }

        /**
         * The relation between the pixel grid of this image and that of another one read from the same source, in
         * pixel-edge coordinates (voxel {@code i} spans {@code [i, i+1]}): {@code q = a * p + b}, per axis. Levels
         * are assumed to be block-aligned (the usual half-voxel origin shift of downsampled levels).
         *
         * @param to the grid to map to
         * @return {a, b}, each being {x, y, z}
         * @throws IllegalArgumentException if a downsampling factor is invalid
         */
        public double[][] mappingTo(final CropMetadata to) {
            final double[] a = new double[3];
            final double[] b = new double[3];
            for (int d = 0; d < 3; d++) {
                final double ff = downsampling()[d];
                final double ft = to.downsampling()[d];
                if (ff <= 0 || ft <= 0) throw new IllegalArgumentException("Invalid downsampling factor");
                a[d] = ff / ft;
                b[d] = a[d] * voxelMin()[d] - to.voxelMin()[d];
            }
            return new double[][] { a, b };
        }

        /**
         * The voxels of another grid covered by an image on this grid (voxels partially covered are included)
         *
         * @param size the size of the image (x, y, z)
         * @param to   the grid to map to
         * @return {min, max}, the first and last voxel indices (x, y, z) on the grid of {@code to}
         * @throws IllegalArgumentException if a downsampling factor is invalid
         */
        public long[][] footprintIn(final long[] size, final CropMetadata to) {
            final double[][] ab = mappingTo(to);
            final long[] min = new long[3];
            final long[] max = new long[3];
            for (int d = 0; d < 3; d++) {
                // Tolerance for rounding errors of non-integer downsampling factors
                min[d] = (long) Math.floor(ab[1][d] + 1e-6);
                max[d] = Math.max(min[d], (long) Math.ceil(ab[0][d] * size[d] + ab[1][d] - 1e-6) - 1);
            }
            return new long[][] { min, max };
        }

        /** A crop of the full resolution level */
        public CropMetadata(final long[] voxelMin, final int channel, final int frame) {
            this(voxelMin, channel, frame, 0, new double[] { 1, 1, 1 });
        }
    }

    /**
     * Stores where a materialized crop comes from as image properties (see
     * {@link ImagePlus#setProp(String, String)}), so that the information is saved with the image (e.g., in TIFF
     * files) and can be recovered by {@link #getCropMetadata(ImagePlus)}.
     *
     * @param imp      the crop
     * @param voxelMin the minimum voxel index of the crop in the source's own grid (x, y, z)
     * @param channel  the (1-based) source channel
     * @param frame    the (1-based) source frame
     */
    public static void setCropMetadata(final ImagePlus imp, final long[] voxelMin, final int channel,
            final int frame) {
        setCropMetadata(imp, voxelMin, channel, frame, 0, null);
    }

    /**
     * As {@link #setCropMetadata(ImagePlus, long[], int, int)}, for a crop read from a resolution level of the
     * source. Together with the image's calibration, this allows items derived from the crop (e.g., ROIs) to be
     * mapped back to full resolution.
     *
     * @param imp          the crop
     * @param voxelMin     the minimum voxel index of the crop in the grid of the resolution level it was read from
     *                     (x, y, z)
     * @param channel      the (1-based) source channel
     * @param frame        the (1-based) source frame
     * @param level        the resolution level the crop was read from (0 is full resolution)
     * @param downsampling how much coarser that level is than full resolution, along each axis (x, y, z).
     *                     Ignored for level 0
     */
    public static void setCropMetadata(final ImagePlus imp, final long[] voxelMin, final int channel,
            final int frame, final int level, final double[] downsampling) {
        if (imp == null || voxelMin == null || voxelMin.length != 3) return;
        if (level < 0 || (level > 0 && (downsampling == null || downsampling.length != 3))) return;
        imp.setProp(CROP_VERSION_KEY, (level > 0) ? CROP_VERSION_LEVELS : CROP_VERSION);
        imp.setProp(CROP_VOXEL_MIN_KEY, voxelMin[0] + "," + voxelMin[1] + "," + voxelMin[2]);
        imp.setProp(CROP_CHANNEL_KEY, String.valueOf(channel));
        imp.setProp(CROP_FRAME_KEY, String.valueOf(frame));
        if (level > 0) {
            imp.setProp(CROP_LEVEL_KEY, String.valueOf(level));
            imp.setProp(CROP_DOWNSAMPLING_KEY, downsampling[0] + "," + downsampling[1] + "," + downsampling[2]);
        }
    }

    /**
     * Retrieves the metadata stored by {@link #setCropMetadata(ImagePlus, long[], int, int)}.
     *
     * @param imp the image
     * @return the metadata, or null if the image has none (or it could not be parsed)
     */
    public static CropMetadata getCropMetadata(final ImagePlus imp) {
        if (imp == null) return null;
        final String version = imp.getProp(CROP_VERSION_KEY);
        final boolean hasLevel = CROP_VERSION_LEVELS.equals(version);
        if (!hasLevel && !CROP_VERSION.equals(version)) return null;
        try {
            final String[] xyz = imp.getProp(CROP_VOXEL_MIN_KEY).split(",");
            if (xyz.length != 3) return null;
            final long[] min = { Long.parseLong(xyz[0].trim()), Long.parseLong(xyz[1].trim()),
                    Long.parseLong(xyz[2].trim()) };
            final int channel = Integer.parseInt(imp.getProp(CROP_CHANNEL_KEY).trim());
            final int frame = Integer.parseInt(imp.getProp(CROP_FRAME_KEY).trim());
            if (!hasLevel) return new CropMetadata(min, channel, frame);
            final int level = Integer.parseInt(imp.getProp(CROP_LEVEL_KEY).trim());
            final String[] fxyz = imp.getProp(CROP_DOWNSAMPLING_KEY).split(",");
            if (level < 1 || fxyz.length != 3) return null;
            final double[] factors = { Double.parseDouble(fxyz[0].trim()), Double.parseDouble(fxyz[1].trim()),
                    Double.parseDouble(fxyz[2].trim()) };
            return new CropMetadata(min, channel, frame, level, factors);
        } catch (final NullPointerException | NumberFormatException ex) {
            return null;
        }
    }

    private static void checkImage(final ImagePlus imp) {
        if (imp == null) throw new IllegalArgumentException("No image");
        if (imp.getNChannels() > 1 || imp.getNFrames() > 1 || imp.getBitDepth() == 24)
            throw new IllegalArgumentException("Only single-channel, single-timepoint, grayscale images are supported");
    }

    /**
     * @param imp the image
     * @return false if the image has 32-bit pixels with non-integer values (or NaN), i.e., if it cannot hold labels
     */
    public static boolean isIntegerValued(final ImagePlus imp) {
        if (imp == null) return false;
        if (imp.getBitDepth() != 32) return true;
        final ImageStack stack = imp.getStack();
        for (int i = 1; i <= stack.getSize(); i++) {
            for (final float v : (float[]) stack.getProcessor(i).getPixels()) {
                if (v != Math.rint(v)) return false;
            }
        }
        return true;
    }

    /**
     * @param imp  the image to be mapped by {@link #rescaleLabels(ImagePlus, CropMetadata, CropMetadata,
     *             ImgUtils.LabelReduction)} or {@link #rescaleIntensity(ImagePlus, CropMetadata, CropMetadata)}
     * @param from the grid of {@code imp}
     * @param to   the grid to map to
     * @return the memory needed for the result, in bytes
     * @throws IllegalArgumentException if the image is not supported
     */
    public static long rescaledImageBytes(final ImagePlus imp, final CropMetadata from, final CropMetadata to) {
        return rescaledImageBytes(imp, from, to, null);
    }

    /**
     * As {@link #rescaledImageBytes(ImagePlus, CropMetadata, CropMetadata)}, for a region of the target grid
     *
     * @param imp    the image to be mapped
     * @param from   the grid of {@code imp}
     * @param to     the grid to map to
     * @param target the region of the result, in voxel indices of the grid described by {@code to} (relative to its
     *               {@link CropMetadata#voxelMin()}). Null for the whole footprint of {@code imp}
     * @return the memory needed for the result, in bytes
     * @throws IllegalArgumentException if the image is not supported
     */
    public static long rescaledImageBytes(final ImagePlus imp, final CropMetadata from, final CropMetadata to,
            final net.imglib2.Interval target) {
        checkImage(imp);
        final double[][] ab = from.mappingTo(to);
        final net.imglib2.FinalInterval source = new net.imglib2.FinalInterval(new long[3],
                new long[] { imp.getWidth() - 1, imp.getHeight() - 1, imp.getNSlices() - 1 });
        final net.imglib2.Interval region = (target != null) ? target : ImgUtils.mapFootprint(source, ab[0], ab[1]);
        return net.imglib2.util.Intervals.numElements(region) * (imp.getBitDepth() / 8);
    }

    /**
     * Maps a label image (or a binary mask) to the pixel grid of another resolution level of the source it was read
     * from, without creating new labels (see
     * {@link ImgUtils#rescaleLabels(net.imglib2.RandomAccessibleInterval, double[], double[], net.imglib2.Interval,
     * ImgUtils.LabelReduction)}). The result covers the footprint of {@code labels}. It has the type of
     * {@code labels}, is calibrated for its level, and holds the metadata locating it in the source (see
     * {@link #getCropMetadata(ImagePlus)}). May take long, and does not need to run on the EDT. Use
     * {@link #rescaledImageBytes(ImagePlus, CropMetadata, CropMetadata)} to check that the result fits in memory.
     *
     * @param labels    the image, with integer labels. Single channel and timepoint
     * @param from      the grid of {@code labels}, e.g., {@link #getCropMetadata(ImagePlus)}
     * @param to        the grid to map to, e.g., {@link CropMetadata#ofLevel(int, double[])}
     * @param reduction the rule used when a voxel of the result covers several voxels of {@code labels}
     * @return the new image
     * @throws IllegalArgumentException if the image is not supported (e.g., 32-bit with non-integer values) or the
     *                                  grids are invalid
     */
    public static ImagePlus rescaleLabels(final ImagePlus labels, final CropMetadata from, final CropMetadata to,
            final ImgUtils.LabelReduction reduction) {
        return rescaleLabels(labels, from, to, reduction, null);
    }

    /**
     * As {@link #rescaleLabels(ImagePlus, CropMetadata, CropMetadata, ImgUtils.LabelReduction)}, computing only a
     * region of the result (e.g., the window needed at full resolution, instead of the whole footprint)
     *
     * @param labels    the image, with integer labels. Single channel and timepoint
     * @param from      the grid of {@code labels}
     * @param to        the grid to map to
     * @param reduction the rule used when a voxel of the result covers several voxels of {@code labels}
     * @param target    the region of the result, in voxel indices of the grid described by {@code to} (relative to
     *                  its {@link CropMetadata#voxelMin()}). Voxels outside the footprint of {@code labels} are 0.
     *                  Null for the whole footprint
     * @return the new image, holding the position of the region in its metadata
     * @throws IllegalArgumentException if the image is not supported or the grids are invalid
     */
    public static ImagePlus rescaleLabels(final ImagePlus labels, final CropMetadata from, final CropMetadata to,
            final ImgUtils.LabelReduction reduction, final net.imglib2.Interval target) {
        checkImage(labels);
        if (!isIntegerValued(labels))
            throw new IllegalArgumentException("The image has non-integer values: scale it as an intensity image");
        return rescale(labels, from, to, reduction, target);
    }

    /**
     * As {@link #rescaleLabels(ImagePlus, CropMetadata, CropMetadata, ImgUtils.LabelReduction)}, for an image of
     * intensity values, which are interpolated when mapped to a finer grid and averaged when mapped to a coarser one
     * (see {@link ImgUtils#rescaleIntensity(net.imglib2.RandomAccessibleInterval, double[], double[],
     * net.imglib2.Interval)}). E.g., a probability map computed at a coarse level.
     *
     * @param imp  the image. Single channel and timepoint
     * @param from the grid of {@code imp}, e.g., {@link #getCropMetadata(ImagePlus)}
     * @param to   the grid to map to, e.g., {@link CropMetadata#ofLevel(int, double[])}
     * @return the new image
     * @throws IllegalArgumentException if the image is not supported or the grids are invalid
     */
    public static ImagePlus rescaleIntensity(final ImagePlus imp, final CropMetadata from, final CropMetadata to) {
        return rescaleIntensity(imp, from, to, null);
    }

    /**
     * As {@link #rescaleIntensity(ImagePlus, CropMetadata, CropMetadata)}, computing only a region of the result
     *
     * @param imp    the image. Single channel and timepoint
     * @param from   the grid of {@code imp}
     * @param to     the grid to map to
     * @param target the region of the result, in voxel indices of the grid described by {@code to} (relative to its
     *               {@link CropMetadata#voxelMin()}). Null for the whole footprint
     * @return the new image, holding the position of the region in its metadata
     * @throws IllegalArgumentException if the image is not supported or the grids are invalid
     */
    public static ImagePlus rescaleIntensity(final ImagePlus imp, final CropMetadata from, final CropMetadata to,
            final net.imglib2.Interval target) {
        checkImage(imp);
        return rescale(imp, from, to, null, target);
    }

    /**
     * A lazily computed result of mapping an image between grids, see
     * {@link #rescaleLabelsView(ImagePlus, CropMetadata, CropMetadata, ImgUtils.LabelReduction,
     * net.imglib2.Interval)}
     *
     * @param view the pixels (zero-min). Voxel 0 is the first voxel of the region, i.e., {@code tag.voxelMin()}
     * @param tag  the grid of {@code view}: the level and the position of its first voxel in the grid of the level
     * @param <T>  the pixel type
     */
    public record ScaledView<T extends RealType<T> & NativeType<T>>(Img<T> view, CropMetadata tag) {
    }

    /**
     * As {@link #rescaleLabels(ImagePlus, CropMetadata, CropMetadata, ImgUtils.LabelReduction,
     * net.imglib2.Interval)}, but nothing is computed (or allocated) until voxels are read: the result is a cell
     * image whose cells are computed on demand and cached (see
     * {@link ImgUtils#rescaleLabelsView(RandomAccessibleInterval, double[], double[], net.imglib2.Interval,
     * ImgUtils.LabelReduction)}). For results that may not fit in memory
     *
     * @param labels    the image, with integer labels. Single channel and timepoint
     * @param from      the grid of {@code labels}
     * @param to        the grid to map to
     * @param reduction the rule used when a voxel of the result covers several voxels of {@code labels}
     * @param target    the region of the result, in voxel indices of the grid described by {@code to}. Null for the
     *                  whole footprint
     * @return the view and its metadata
     * @throws IllegalArgumentException if the image is not supported or the grids are invalid
     */
    @SuppressWarnings({ "unchecked", "rawtypes" })
    public static ScaledView<?> rescaleLabelsView(final ImagePlus labels, final CropMetadata from,
            final CropMetadata to, final ImgUtils.LabelReduction reduction, final net.imglib2.Interval target) {
        checkImage(labels);
        if (!isIntegerValued(labels))
            throw new IllegalArgumentException("The image has non-integer values: scale it as an intensity image");
        final double[][] ab = from.mappingTo(to);
        final RandomAccessibleInterval rai = ImgUtils.getCtSlice3d(labels, 1, 1);
        final net.imglib2.Interval region = (target != null) ? target : ImgUtils.mapFootprint(rai, ab[0], ab[1]);
        return new ScaledView(ImgUtils.rescaleLabelsView(rai, ab[0], ab[1], region, reduction),
                viewTag(region, from, to));
    }

    /**
     * As {@link #rescaleLabelsView(ImagePlus, CropMetadata, CropMetadata, ImgUtils.LabelReduction,
     * net.imglib2.Interval)}, for an image of intensity values
     *
     * @param imp    the image. Single channel and timepoint
     * @param from   the grid of {@code imp}
     * @param to     the grid to map to
     * @param target the region of the result, in voxel indices of the grid described by {@code to}. Null for the
     *               whole footprint
     * @return the view and its metadata
     * @throws IllegalArgumentException if the image is not supported or the grids are invalid
     */
    @SuppressWarnings({ "unchecked", "rawtypes" })
    public static ScaledView<?> rescaleIntensityView(final ImagePlus imp, final CropMetadata from,
            final CropMetadata to, final net.imglib2.Interval target) {
        checkImage(imp);
        final double[][] ab = from.mappingTo(to);
        final RandomAccessibleInterval rai = ImgUtils.getCtSlice3d(imp, 1, 1);
        final net.imglib2.Interval region = (target != null) ? target : ImgUtils.mapFootprint(rai, ab[0], ab[1]);
        return new ScaledView(ImgUtils.rescaleIntensityView(rai, ab[0], ab[1], region), viewTag(region, from, to));
    }

    private static CropMetadata viewTag(final net.imglib2.Interval region, final CropMetadata from,
            final CropMetadata to) {
        final long[] min = new long[3];
        for (int d = 0; d < 3; d++)
            min[d] = region.min(d) + to.voxelMin()[d];
        return new CropMetadata(min, from.channel(), from.frame(), to.level(), to.downsampling().clone());
    }

    // A null reduction maps intensities. A null target is the footprint of the image
    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static ImagePlus rescale(final ImagePlus imp, final CropMetadata from, final CropMetadata to,
            final ImgUtils.LabelReduction reduction, final net.imglib2.Interval box) {
        final double[][] ab = from.mappingTo(to);
        final RandomAccessibleInterval rai = ImgUtils.getCtSlice3d(imp, 1, 1);
        final net.imglib2.Interval target = (box != null) ? box : ImgUtils.mapFootprint(rai, ab[0], ab[1]);
        final net.imglib2.img.Img scaled = (reduction == null) ? ImgUtils.rescaleIntensity(rai, ab[0], ab[1], target)
                : ImgUtils.rescaleLabels(rai, ab[0], ab[1], target, reduction);
        final String title = imp.getTitle() + " (level " + to.level() + ")";
        ImagePlus result;
        try {
            result = ImgUtils.raiToImpFast(scaled, title);
        } catch (final Exception ex) {
            SNTUtils.log("raiToImpFast() failed (" + ex + "); falling back to raiToImp().duplicate()");
            result = ImgUtils.raiToImp(scaled, title).duplicate();
        }
        final Calibration cal = imp.getCalibration().copy();
        cal.pixelWidth *= to.downsampling()[0] / from.downsampling()[0];
        cal.pixelHeight *= to.downsampling()[1] / from.downsampling()[1];
        cal.pixelDepth *= to.downsampling()[2] / from.downsampling()[2];
        result.setCalibration(cal);
        result.setLut(imp.getProcessor().getLut());
        result.setDisplayRange(imp.getDisplayRangeMin(), imp.getDisplayRangeMax());
        final long[] min = new long[3];
        for (int d = 0; d < 3; d++)
            min[d] = target.min(d) + to.voxelMin()[d];
        setCropMetadata(result, min, from.channel(), from.frame(), to.level(), to.downsampling());
        return result;
    }

    /**
     * Used by SNT to tag an image as a Display Canvas (typically a blank placeholder image).
     * @param imp the image to be tagged
     */
    public static void setIsDisplayCanvas(final ImagePlus imp) {
        if (imp != null) DISPLAY_CANVAS_TAGS.add(imp);
    }

    /**
     * Checks whether an image is a placeholder canvas
     * @param imp the image to be checked
     * @return true if {@link setIsDisplayCanvas(ImagePlus)} was previous called on {@code imp}
     */
    public static boolean isDisplayCanvas(final ImagePlus imp) {
        return imp != null && DISPLAY_CANVAS_TAGS.contains(imp);
    }

    /**
     * Removes {@code imp} from both the materialized-crop and display-canvas tag registries. Call once an image is
     * known to be closed/discarded, for deterministic (rather than GC-timed) cleanup; harmless if {@code imp} was never
     * tagged.
     *
     * @param imp the image to forget
     */
    public static void forgetTags(final ImagePlus imp) {
        if (imp == null) return;
        MATERIALIZED_CROP_TAGS.remove(imp);
        DISPLAY_CANVAS_TAGS.remove(imp);
    }

    /**
     * Clears both tag registries entirely. Intended as a session-teardown safety net, not for routine use: individual
     * images are already forgotten via {@link #forgetTags(ImagePlus)} as they close.
     */
    public static void clearAllTags() {
        MATERIALIZED_CROP_TAGS.clear();
        DISPLAY_CANVAS_TAGS.clear();
    }

    /**
     * Returns all currently open images in ImageJ's {@link ij.WindowManager}.
     *
     * @return array of open {@link ImagePlus} instances, or an empty array if
     *         none are open
     */
    public static ImagePlus[] getOpenImages() {
        final int[] ids = ij.WindowManager.getIDList();
        if (ids == null) return new ImagePlus[0];
        return Arrays.stream(ids)
                .mapToObj(ij.WindowManager::getImage)
                .filter(Objects::nonNull)
                .toArray(ImagePlus[]::new);
    }

    /**
     * Returns all currently open images in ImageJ that were not created by SNT.
     *
     * @return array of open {@link ImagePlus} instances, or an empty array if non-SNT created images are open
     */
    public static ImagePlus[] getNonSNTOpenImages() {
        final int[] ids = ij.WindowManager.getIDList();
        if (ids == null) return new ImagePlus[0];
        return Arrays.stream(ids)
                .mapToObj(ij.WindowManager::getImage)
                .filter(Objects::nonNull)
                .filter(imp -> !ImpUtils.isMaterializedCrop(imp))
                .filter(imp -> !ImpUtils.isDisplayCanvas(imp))
                .toArray(ImagePlus[]::new);
    }

    /**
     * Script-friendly method for merging separate channels into a multichannel composite image.
     *
     * @param imps The channels to be merged (Array, Collection, Iterable, or comma-separated images).
     * @return the composite image, or if {@code imps} is a single image, that same image.
     */
    public static ImagePlus mergeChannels(final Object... imps) {
        if (imps == null || imps.length == 0) return null;

        // Unwrap if a single collection/array/image was passed into the varargs parameter
        final Object target = (imps.length == 1) ? imps[0] : imps;

        switch (target) {
            case null -> {
                return null;
            }
            case ImagePlus[] imagePluses -> {
                return RGBStackMerge.mergeChannels(imagePluses, false);
            }
            case Object[] objArray -> {
                // Catches generic arrays, Python sequences, or comma-separated varargs
                final List<ImagePlus> list = new ArrayList<>();
                for (final Object obj : objArray) {
                    if (obj instanceof ImagePlus imp) list.add(imp);
                }
                return RGBStackMerge.mergeChannels(list.toArray(new ImagePlus[0]), false);
            }
            case Iterable<?> iterable -> {
                final List<ImagePlus> list = new ArrayList<>();
                for (final Object obj : iterable) { // Handles all Collections (Lists, Sets) and Iterables
                    if (obj instanceof ImagePlus imp) list.add(imp);
                }
                return RGBStackMerge.mergeChannels(list.toArray(new ImagePlus[0]), false);
            }
            case ImagePlus imagePlus -> {
                return imagePlus;
            }
            default -> throw new IllegalArgumentException("Unsupported input type: " + target.getClass().getName());
        }
    }

	/**
	 * Renders the canvas of an image as currently displayed (zoom, overlays and
	 * custom painting included) into a new RGB image.
	 *
	 * @param imp the displayed image
	 * @return the snapshot, at the resolution of the screen, or {@code null} if
	 *         the image has no visible canvas or it could not be rendered
	 */
	public static ImagePlus snapshot(final ImagePlus imp) {
		final ImageCanvas canvas = (imp == null) ? null : imp.getCanvas();
		if (canvas == null || canvas.getWidth() <= 0 || canvas.getHeight() <= 0)
			return null;
		try {
			final GraphicsConfiguration gc = canvas.getGraphicsConfiguration();
			final double scale = (gc == null) ? 1 : Math.max(1, gc.getDefaultTransform().getScaleX());
			final BufferedImage bi = new BufferedImage((int) Math.round(canvas.getWidth() * scale),
					(int) Math.round(canvas.getHeight() * scale), BufferedImage.TYPE_INT_RGB);
			final Graphics2D g = bi.createGraphics();
			try {
				g.scale(scale, scale);
				canvas.paint(g);
			} finally {
				g.dispose();
			}
			return new ImagePlus(imp.getTitle(), bi);
		} catch (final RuntimeException ex) {
			SNTUtils.error("Snapshot: the canvas could not be rendered", ex);
			return null;
		}
	}
}
