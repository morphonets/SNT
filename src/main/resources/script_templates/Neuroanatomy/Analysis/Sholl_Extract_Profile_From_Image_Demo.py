#@LogService log

"""
file:       Sholl_Extract_Profile_From_Image_Demo.py
keywords:   bitmap, intersections, no tracing
author:     Tiago Ferreira
info:       Demonstrates how to programmatically obtain a Sholl profile from a 
            segmented image
"""
from ij import IJ
from sc.fiji.snt.analysis.sholl import ShollUtils
from sc.fiji.snt.analysis.sholl.gui import ShollPlot
from sc.fiji.snt.analysis.sholl.math import LinearProfileStats
from sc.fiji.snt.analysis.sholl.parsers import (ImageParser2D, ImageParser3D)


def main(imp):

    # We may want to set specific options depending on whether we are parsing a
    # 2D or a 3D image. If the image has multiple channels/time points, we set
    # the C,T position to be analyzed by activating them. The channel and frame
    # will be stored in the profile properties map and can be retrieved later
    is2D = imp.getNSlices() == 1
    if is2D:
        parser = ImageParser2D(imp)
        parser.setRadiiSpan(5, ImageParser2D.MEDIAN) # 5 samples/radius, median integration
        parser.setPosition(1, 1, 1) # channel, slice, frame
    else:
        parser = ImageParser3D(imp)
        parser.setSkipSingleVoxels(True) # ignore isolated voxels
        parser.setPosition(1, 1) # channel, frame

    # Segmentation: we can set the threshold in one of 2 ways:
    # 1. explicitly: parser.setThreshold(lower_t, upper_t)
    # 2. from the image itself: e.g., IJ.setAutoThreshold(imp, "Huang")
    # If the image is already binarized, we can skip setting threshold levels
    if not (imp.isThreshold() or imp.getProcessor().isBinary()):
        IJ.setAutoThreshold(imp, "Otsu dark")

    # Center: the x,y,z coordinates of center of analysis. In a real-case usage
    # these would be retrieved from ROIs or a centroid of a segmentation routine.
    # If no ROI exists coordinates can be set in spatially calibrated units
    # (floats) or pixel coordinates (integers)
    if imp.getRoi() is None:
        xc = int(round(imp.getWidth() / 2))
        yc = int(round(imp.getHeight() / 2))
        zc = int(round(imp.getNSlices() / 2))
        parser.setCenterPx(xc, yc, zc)  # center of image
    else:
        parser.setCenterFromROI()

    # Sampling distances: start radius (sr), step size (ss) and end radius (er).
    # A step size of zero would mean 'continuous sampling'. Note that end radius
    # could also be set programmatically, e.g., from a ROI
    parser.setRadii(10, 5, parser.maxPossibleRadius()) # (sr, ss, er)

    # We could now set further options as we would do in the dialog prompt
    parser.setHemiShells('none') # Use hemi-shells?
    # (...)

    # Parse the image. This may take a while depending on image size. 3D images
    # will be parsed using the number of threads specified in ImageJ's settings
    parser.parse()
    if not parser.successful():
        log.error(imp.getTitle() + " could not be parsed!!!")
        return

    # We can e.g., access the 'Sholl mask', a synthetic image in which foreground
    # pixels have been assigned the no. of intersections
    parser.getMask().show()

    # Now we can access the Sholl profile
    profile = parser.getProfile()
    if profile.isEmpty():
        log.error("All intersection counts were zero! Invalid threshold range!?")
        return

    # We can now access all the measured data stored in 'profile': Let's display
    # the sampling shells and the detected sites of intersections (NB: If the
    # image already has an overlay, it will be cleared)
    profile.getROIs(imp)

    # Minor cleanup of the data (zero counts at the periphery carry no information)
    profile.trimZeroCounts()

    # Statistics: Linear stats are computed from the sampled data. Optionally, a
    # polynomial can be fitted to it. See Sholl_Extensive_Stats_Demo for details
    stats = LinearProfileStats(profile)
    # findBestFit() fits the polynomial of best degree (from, to, min R^2, min p-value)
    best_degree = stats.findBestFit(1, 30, 0.7, 0.05)
    fitted = best_degree > 0
    if fitted:
        print("Best polynomial fit: degree " + str(best_degree))
    print("Max: " + str(stats.getMax(fitted)))
    print("Mean: " + str(stats.getMean(fitted)))
    print("Intersecting radii: " + str(stats.getIntersectingRadii(fitted)))

    # Plot the profile (and fit, if any)
    ShollPlot(stats).show()


# For this demo we are going to use the ddaC sample image. But you could specify
# an image file as input. In that case you would be able to use the 'Batch' button
# of the Script Editor (next to 'Run') to apply the script to multiple images
# directly. Pretty neat, hm? Here is how it can be done:

#@String(value="For a demo, leave the field below empty.", visibility="MESSAGE") msg
#@File(label="Path to image:", required=false) img_file

if img_file:
    image = IJ.openImage(img_file.getAbsolutePath())
else:
    image = ShollUtils.sampleImage()

if image:
    image.show() ## Could be ommited. Image does not need to be displayed
    main(image)
else:
    print("Image could not be obtained")
