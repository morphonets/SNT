# @String(value="This script measures all SWC/TRACES files in a directory.<br>Measurements are specified in a subsequent prompt",visibility="MESSAGE") msg
# @File(label="Input directory", style="directory") inputDir
# @String(label="Consider only filenames containing",description="Clear field for no filtering",value="") nameFilter
# @boolean(label="Include subdirectories") recursive
# @UIService uiservice

// file: Measure_Multiple_Reconstructions_(With_Options).groovy
// keywords: bulk, morphometry, metrics, table

import sc.fiji.snt.Tree
import sc.fiji.snt.gui.MeasureUI

trees = Tree.listFromDir(inputDir.getAbsolutePath(), nameFilter)
if (recursive)
	inputDir.eachDirRecurse { trees += Tree.listFromDir(it.getAbsolutePath(), nameFilter) }
if (trees)
	new MeasureUI(trees).setVisible(true)
else
	uiservice.showDialog('No files matched the specified criteria','Error')
println("Exiting script")
