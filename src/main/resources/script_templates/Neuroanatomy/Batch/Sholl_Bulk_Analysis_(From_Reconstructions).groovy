# @ImageJ ij


/**
 * file:   Sholl_Bulk_Analysis_(From_Reconstructions).groovy
 * keywords: batch, profile, swc, table
 * author: Tiago Ferreira
 * info:   Runs Sholl Analysis (Tracings) on a directory
 */

import sc.fiji.snt.plugin.ShollAnalysisBulkTreeCmd

ij.command().run(ShollAnalysisBulkTreeCmd.class, true)
