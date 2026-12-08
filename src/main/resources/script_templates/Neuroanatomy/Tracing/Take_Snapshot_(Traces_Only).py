# @String(value="<HTML>This script creates an illustration of a tracing canvas.<br>N.B.: Paths can also be exported as vector graphics<br>using <i>Reconstruction Plotter...</i> or <i>Create Figure...</i>",visibility="MESSAGE") msg
# @String(label="Tracing Canvas", choices={"XY", "ZY", "XZ"}, style="radioButtonHorizontal") view
# @ColorRGB(label="Background color", required='false') bckgrnd
# @LegacyService ls
# @SNTService snt
# @UIService ui

"""
file:       Take_Snapshot_(Traces_Only).py
keywords:   screenshot, canvas, overlay, export
author:     Tiago Ferreira
version:    20260731
info:       Displays a WYSIWYG image of a tracing canvas without displaying
            image data (see Take_Snapshot.py for details)
"""

from sc.fiji.snt import Tree
from org.scijava.util import ColorRGB

snt.requireVersion("5.0.14") # SNT version required to run this script

def run():

    # Exit if SNT is not running
    if not snt.isActive():
        ui.showDialog("SNT does not seem to be running. Exiting..", "Error")
        return

    # This script's snapshot mechanism is classic-canvas-based (XY/ZY/XZ panes), which don't
    # exist in Stream mode. BVV has its own native snapshot capture (press Shift+S) instead
    if snt.isStreamMode():
        ui.showDialog("Snapshots of XY/ZY/XZ tracing canvases are not available in Stream "
                      "mode. If tracing in BVV, use its own snapshot capture (Shift+S) instead.",
                      "Not Available in Stream Mode")
        return

    # Refresh displays (just in case something needs to be updated)
    snt.updateViewers()

    # Retrieve all paths from the plugin
    tree = snt.getTree()

    background = ColorRGB('white') if bckgrnd is None else bckgrnd
    try:
        snap = snt.getInstance().captureView(view, background)
        snap.show()
        ls.runLegacyCommand("ij.plugin.ScaleBar", " width=50 ")
    except:
        ui.showDialog("%s canvas does not seem to be available." % view, "Error")
        return


run()
