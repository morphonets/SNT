# @Context context
# @SNTService snt
# @UIService ui


"""
file:       Scripted_Tracing_Demo.py
keywords:   A*, scripting, running instance
author:     Tiago Ferreira
version:    20260731
info:       Exemplifies how to programmatically interact with a running
            instance of SNT to perform auto-tracing tasks.
"""

import math
from sc.fiji.snt import (Path, PathAndFillManager, SNT, SNTUI, Tree)
from sc.fiji.snt.util import PointInImage
from sc.fiji.snt.analysis import TreeStatistics
from sc.fiji.snt.viewer import (Viewer2D, Viewer3D)

def run():

    snt.requireVersion("5.0.14") # SNT version required to run this script

    # This demo relies on a classic (in-core) ImagePlus throughout (rebuildDisplayCanvases(),
    # a placeholder demo image fallback, etc.), none of which is compatible with an existing
    # Stream ("SNT Stream") session, so check for that first
    if snt.isStreamMode():
        ui.showDialog("This demo requires a classic (non-streamed) image and is not compatible "
                      "with the current Stream-mode session. Please close/restart SNT in "
                      "Standard mode before running it.", "Not Available in Stream Mode")
        return

    # Let's start SNT's GUI if it is currently not running. If you are
    # running this script headless, the GUI won't be displayed, so
    # throughout the script we'll check frequently if the UI is present
    if not snt.getUI():
        imp = snt.demoImage("OP1")
        snt.initialize(imp, True)  # args: image (file path allowed), display GUI?
    elif not snt.getUI().isReady():
        ui.showDialog("Demo cannot run in current state: UI not ready", "Error")
        return

    # For basic functionality we can call SNTService directly: E.g.:
    # https://javadoc.scijava.org/SNT/sc/fiji/snt/SNTService.html
    print("There are currently %s traced paths" % snt.getPaths().size())
    print("...of which %s are selected" % snt.getSelectedPaths().size())

    # But for more advanced features, we need to access SNT and
    # PathAndFillManager (the latter manages all things related to Paths):
    # https://javadoc.scijava.org/SNT/index.html?sc/fiji/snt/SNT.html
    # https://javadoc.scijava.org/SNT/index.html?sc/fiji/snt/PathAndFillManager.html
    plugin = snt.getInstance()
    pafm = snt.getPathAndFillManager()
    imp = plugin.getImagePlus()

    # Now let's do some auto-tracing. But first let's remember the current
    # status of the plugin so that we can restore things at the end
    state = plugin.getUI().getState() if snt.getUI() else SNTUI.READY
    plugin.changeUIState(SNTUI.READY)
    astar_enabled = plugin.isAstarEnabled()

    # We'll also toggle checkboxes in the "Filters for Visibility of Paths"
    # widget to ensure paths created by this script remain visible
    plugin.getUI().setVisibilityFilter("Only selected", False)

    # We need an image: if none exists, we'll create a placeholder display
    # canvas. If that is not possible, we'll default to SNT's "demo" image
    if imp is None and pafm.size() > 0:
        plugin.rebuildDisplayCanvases()
        imp = plugin.getImagePlus()
    if imp is None:
        imp = snt.demoImage("OP1")
        snt.initialize(imp, True)
        imp = plugin.getImagePlus()

    # Let's first announce (discretely) our scripting intentions
    msg = "SNT is being scripted!"
    if snt.getUI():
        plugin.getUI().showStatus(msg, True)
    plugin.setCanvasLabelAllPanes(msg)

    # In a real-world scenario we would have a routine in place to detect seed
    # points for auto-tracing. For this demo, let's just use the center pixel
    # of the Z-plane currently being traced as the start [s] point. Because this
    # demo knows nothing about the current image (and this center voxel), we'll
    # tur-off the A* Search algorithm
    plugin.enableAstar(False)
    sx = imp.getCalibration().getX(imp.getWidth()) / 2
    sy = imp.getCalibration().getY(imp.getHeight()) / 2
    z = 1 if imp.getNSlices() == 1 else imp.getCalibration().getZ(imp.getZ() - 1)  # 1-based index

    # Define a Tree (a collection of Paths) to hold all the paths we'll create
    tree = Tree()

    # Let's use some other random point for the end-point [e] of the Path, such
    # as the top-center voxel (we need at least 2 points to auto-trace a Path)
    ex = sx
    ey = 0

    # Lets's compute the path between these two seeds (since A* is disabled,
    # the path will be a straight line between the two points). A point in the
    # tracing space (always in spatially calibrated units!) is defined through
    # a PointInImage object
    # https://javadoc.scijava.org/SNT/index.html?sc/fiji/snt/util/PointInImage.html
    p = plugin.autoTrace(PointInImage(sx,sy,z), PointInImage(ex,ey,z), None)
    tree.add(p)

    # Cool. It worked! We can also compute paths from a list of points. Let's
    # create a bunch of child paths, e.g., by rotating the parent path above
    fork_point = p.getNode(0)  # 0-based index
    for deg_angle in range(10, 360, 10):
        angle = math.radians(deg_angle)
        rot_x = sx + math.cos(angle) * (ex - sx) - math.sin(angle) * (ey - sy)
        rot_y = sy + math.sin(angle) * (ex - sx) + math.cos(angle) * (ey - sy)
        path_nodes = [PointInImage(sx, sy, z), PointInImage(rot_x, rot_y, z)]
        child = plugin.autoTrace(path_nodes, fork_point)
        tree.add(child)

    # Now we could, e.g., find out the fluorescent intensities along a path,
    # calculate its node diameters ("fit it" in SNT lingo), or use it to
    # generate a mask ("fill it" in SNT's lingo). For simplicity, let's just
    # get some measurements out of the paths computed so far. The class to
    # script is TreeStatistics
    # https://javadoc.scijava.org/SNT/index.html?sc/fiji/snt/analysis/TreeStatistics.html
    tree_stats = TreeStatistics(tree)
    tree_stats.setContext(context)
    s_stats = tree_stats.getSummaryStats("length")
    print("The mean length is: %s" % s_stats.getMean())
    print("The length variance is: %s" % s_stats.getVariance())

    # Let's also append some data to SNT's table
    table = snt.getTable()
    tree_stats.setTable(table)
    tree_stats.summarize("Scripted Paths", False)

    # Remaining analysis classes can be access using the same scripting
    # pattern. E.g., for a 2D view of paths colored by rotation angle:
    # https://javadoc.scijava.org/SNT/index.html?sc/fiji/snt/viewer/Viewer2D.html
    viewer = Viewer2D(context)
    viewer.add(tree, "y coordinates", "Ice.lut")
    viewer.addColorBarLegend()
    viewer.setTitle("Scripted Paths Rotation Plot")
    viewer.show()

    # Finally, we restore the plugin to its initial status
    ui.showDialog("Press OK to clear scripted paths", "Script Terminated")

    pafm.deletePaths(tree.list())
    plugin.changeUIState(state)
    plugin.enableAstar(astar_enabled)
    plugin.setCanvasLabelAllPanes(None)
    snt.updateViewers()


run()
