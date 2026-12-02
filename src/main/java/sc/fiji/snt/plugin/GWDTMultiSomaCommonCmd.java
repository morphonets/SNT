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

package sc.fiji.snt.plugin;

import ij.ImagePlus;
import net.imagej.ImgPlus;
import org.scijava.module.MutableModuleItem;
import org.scijava.plugin.Parameter;
import org.scijava.widget.Button;
import sc.fiji.snt.SNTUtils;
import sc.fiji.snt.Tree;
import sc.fiji.snt.gui.SomaPalette;
import sc.fiji.snt.seed.SeedOverlay;
import sc.fiji.snt.seed.SeedPoint;
import sc.fiji.snt.tracing.auto.AbstractGWDTTracer;
import sc.fiji.snt.tracing.auto.SomaUtils;
import sc.fiji.snt.util.ImgUtils;
import sc.fiji.snt.util.SNTColor;
import sc.fiji.snt.util.TreeUtils;
import sc.fiji.snt.gui.GuiUtils;

import java.awt.EventQueue;
import java.awt.SecondaryLoop;
import java.awt.Toolkit;
import java.awt.Window;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

/**
 * Abstract base for multi-soma GWDT autotracing commands. Handles soma
 * strategies (auto-detection, seeds, bookmarks/markers), their interactive
 * setup, and the core {@link #runMultiSoma()} workflow. Its parameters are
 * declared in {@link GWDTTracerCommonCmd} (so that they are listed in a
 * sensible order) and hidden by single-cell commands. Subclassed by
 * {@link GWDTMultiSomaCmd} (interactive) and {@link GWDTMultiSomaFileCmd}
 * (batch/file-based).
 *
 * @author Tiago Ferreira
 * @see GWDTMultiSomaCmd
 * @see GWDTMultiSomaFileCmd
 */
public abstract class GWDTMultiSomaCommonCmd extends GWDTTracerCommonCmd {

    private static final String STRAT_AUTO = "Auto-detect somata";
    private static final String STRAT_SEEDS = "Seeds";
    private static final String STRAT_BOOKMARKS = "Bookmarks/markers";
    private static final int NO_PLANE = Integer.MIN_VALUE;
    // The plane (0-based slice, or -1 for a max projection) chosen in the tuning wizard. Not a prompt parameter
    private int tunedZSlice = NO_PLANE;
    private SomaPalette wizard;

    @Override
    protected boolean isMultiSoma() {
        return true;
    }

    /**
     * Initializes multi-soma commands: hides {@code roiPlaneOnly} (no Roi concept applies here) and replaces the
     * choices of {@code somaStrategyChoice} (inherited from the parent, whose Roi-based choices do not apply to
     * multi-soma tracing) by {@code {STRAT_AUTO, STRAT_SEEDS, STRAT_BOOKMARKS}}. It also reports on the input
     * of the strategy chosen (see {@code somaStrategyCallback()}).
     * <p>
     * Unlike the single-cell command, this is <em>not</em> Stream-mode-only
     */
    protected void initMultiSoma() {
        final List<String> choices = List.of(STRAT_AUTO, STRAT_SEEDS, STRAT_BOOKMARKS);
        final MutableModuleItem<String> strategyItem = getInfo().getMutableInput("somaStrategyChoice", String.class);
        if (strategyItem != null) {
            strategyItem.setLabel("Soma source");
            strategyItem.setChoices(choices);
            strategyItem.setDescription("<HTML>How to determine soma locations:<dl>" +
                    "<dt><i>" + STRAT_AUTO + "</i></dt>" +
                    "<dd>Detects all somata (EDT&times;intensity). " + ((somaWizardAvailable())
                    ? "Adjust settings with <i>" + SETUP_LABEL + "</i>. "
                    : "Uses <i>Min. soma radius</i> and <i>Min. inter-soma distance</i>. ") +
                    "Ignores any seeds and bookmarks/markers. To detect somata on another channel (e.g., DAPI), " +
                    "run <i>Detect Soma(s)...</i> on it and choose <i>" + STRAT_SEEDS + "</i></dd>" +
                    "<dt><i>" + STRAT_SEEDS + "</i></dt>" +
                    "<dd>Selected seeds (all visible seeds, if none is selected) define soma locations: one tree " +
                    "per seed. Seeds may have been detected on another channel (e.g., DAPI)</dd>" +
                    "<dt><i>" + STRAT_BOOKMARKS + "</i></dt>" +
                    "<dd>Selected bookmark(s)/marker(s) define soma locations: one tree per entry. " +
                    "If none are selected, all bookmarks/markers used</dd>" +
                    "</dl>");
        }
        if (isFileMode()) {
            somaStrategyChoice = STRAT_AUTO; // no seeds, bookmarks or markers
        } else if (SOMA_BOOKMARK.equals(somaStrategyChoice)) {
            somaStrategyChoice = STRAT_BOOKMARKS; // choice saved by earlier versions
        } else if (somaStrategyChoice == null || !choices.contains(somaStrategyChoice)) {
            somaStrategyChoice = STRAT_AUTO;
        } else if (STRAT_AUTO.equals(somaStrategyChoice) && hasSomaSeeds()) {
            somaStrategyChoice = STRAT_SEEDS; // somata have just been detected: they are likely the input
        }
        resolveInput("roiPlaneOnly");
        if (isFileMode()) resolveInput("somaStatusMsg"); // settings are listed in the prompt
        // The wizard reads the data of the image being traced, which is not available from a file or in Stream mode
        if (somaWizardAvailable()) {
            final MutableModuleItem<Button> setupItem = getInfo().getMutableInput("learnFromSelectedPathsBtn",
                    Button.class);
            if (setupItem != null) {
                setupItem.setLabel(SETUP_LABEL);
                setupItem.setDescription("<HTML>Opens a menu of wizards that set the parameters of this prompt:<br>" +
                        "<i>Neurite Parameters...</i>: learned from example paths<br>" +
                        "<i>Soma Detection...</i>: previewed on the image being traced");
            }
        }
        updateSomaStatus(false);
    }

    @Override
    protected void addSomaSetupItem(final javax.swing.JPopupMenu menu) {
        final javax.swing.JMenuItem item = new javax.swing.JMenuItem("Soma Detection...");
        final boolean auto = STRAT_AUTO.equals(somaStrategyChoice);
        item.setEnabled(auto);
        item.setToolTipText((auto) ? "<HTML>Previews detection on the image being traced.<br>Current: " + somaSummary()
                : "<HTML>Only applies to <i>" + STRAT_AUTO + "</i>");
        item.addActionListener(e -> tuneSomaCallback());
        menu.add(item);
    }

    @Override
    protected void somaStrategyCallback() {
        updateSomaStatus(false); // called from a widget callback: the prompt refreshes itself
    }

    // Reports on the input of the strategy chosen: detection settings (and whether they were previewed), number of
    // seeds/bookmarks to be used, or why there are none
    private void updateSomaStatus(final boolean refresh) {
        final String info = SNTColor.colorToString(GuiUtils.Colors.infoColor());
        final String err = SNTColor.colorToString(GuiUtils.Colors.errorColor());
        String color = info;
        final String txt;
        if (STRAT_SEEDS.equals(somaStrategyChoice)) {
            final SeedOverlay overlay = (snt == null) ? null : snt.getSeedOverlay();
            final int n = seedCandidates().size();
            if (overlay == null || overlay.isEmpty()) {
                color = err;
                txt = "No seeds available";
            } else if (n == 0) {
                color = err;
                txt = "No visible seeds (check confidence range or select seeds)";
            } else {
                txt = n + " seed(s) will be used (" + (overlay.getSelectedSeeds().isEmpty() ? "all visible"
                        : "selected only") + ")";
            }
        } else if (STRAT_BOOKMARKS.equals(somaStrategyChoice)) {
            final int n = (snt == null) ? 0 : getPixelPositionsOfBookmarks(true).size();
            final boolean markers = snt != null && snt.isStreamMode();
            if (n == 0) {
                color = err;
                txt = (markers) ? "No markers available" : "No bookmarks available";
            } else {
                // Selected rows only, unless none is selected (or there is a single row): then all are used
                final int total = getPixelPositionsOfBookmarks(false).size();
                txt = n + " " + ((markers) ? "marker(s)" : "bookmark(s)") + " will be used ("
                        + ((n < total) ? "selected only" : "all") + ")";
            }
        } else if (somaWizardAvailable() && tunedZSlice == NO_PLANE) {
            txt = "Soma detection: not previewed (" + somaSummary() + ")";
        } else {
            txt = "Soma detection: " + somaSummary() + ((tunedZSlice == NO_PLANE) ? "" : ", "
                    + ((tunedZSlice < 0) ? "max projection" : "slice " + (tunedZSlice + 1)));
        }
        setSomaStatus("<HTML><font color='" + color + "'>" + txt + "</font>", refresh);
    }

    private String somaSummary() {
        return String.format("threshold %s, min. radius %.2f, min. distance %s",
                (somaThreshold < 0) ? "auto" : String.format("%.2f", somaThreshold), minSomaRadius,
                (minSomaDistance < 0) ? "off" : (minSomaDistance == 0) ? "auto" : String.format("%.2f", minSomaDistance));
    }

    /**
     * Also closes the soma wizard, if open: it is tied to the prompt, so it must not outlive it (prompt closed or
     * run) nor be left with stale values (defaults applied)
     */
    @Override
    protected void disposeLearnDialog() {
        super.disposeLearnDialog();
        if (wizard != null) wizard.dismiss();
    }

    /** The prompt of the command, to be set as the parent of the tuning wizard (null if not available) */
    protected Window getPromptWindow() {
        return null;
    }

    @Override
    protected void tuneSomaCallback() {
        if (wizard != null) {
            wizard.focus();
            return;
        }
        if (imgChoice != null && !imgChoice.startsWith(IMG_TRACED_CHOICE)) {
            msg("The wizard previews detection on the image being traced. Set <i>Intensity image</i> accordingly.",
                    "Image Not Applicable");
            return;
        }
        final ImagePlus imp = snt.getImagePlus();
        final int slice = (imp == null) ? -1 : imp.getZ() - 1;
        final SomaPalette w = new SomaPalette(snt, new SomaPalette.Params(somaThreshold, minSomaRadius,
                minSomaDistance, (tunedZSlice != NO_PLANE) ? tunedZSlice : slice), slice, -1);
        if (getPromptWindow() != null) w.setParent(getPromptWindow());
        final SomaPalette.Params[] applied = new SomaPalette.Params[1];
        // The callback waits for the wizard so that, once it returns, SciJava refreshes the widgets of the prompt
        // with the values set below. On the EDT, events are still processed while waiting
        final boolean onEdt = EventQueue.isDispatchThread();
        final SecondaryLoop loop = (onEdt) ? Toolkit.getDefaultToolkit().getSystemEventQueue().createSecondaryLoop()
                : null;
        final CountDownLatch latch = new CountDownLatch(1);
        w.addListener(new SomaPalette.Listener() {
            @Override
            public void applied(final SomaPalette.Params params) {
                applied[0] = params;
            }

            @Override
            public void dismissed() {
                // Queued, so that it cannot run before the loop is entered (we are on the EDT until then)
                if (loop != null) EventQueue.invokeLater(loop::exit);
                else latch.countDown();
            }
        });
        wizard = w;
        w.show();
        if (loop != null) {
            loop.enter();
        } else {
            try {
                latch.await();
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        wizard = null;
        final SomaPalette.Params p = applied[0];
        if (p != null) {
            somaThreshold = p.threshold();
            minSomaRadius = p.minRadius();
            minSomaDistance = p.minDistance();
            tunedZSlice = p.zSlice();
            SNTUtils.log("Soma detection plane: " + ((tunedZSlice < 0) ? "max projection" : "slice " + (tunedZSlice + 1)));
            updateSomaStatus(true);
        }
    }

    private boolean hasSomaSeeds() {
        final SeedOverlay overlay = (snt == null) ? null : snt.getSeedOverlay();
        return overlay != null && overlay.list().stream().anyMatch(sd -> "soma".equalsIgnoreCase(sd.type));
    }

    @Override
    protected void readPreferences() {
        super.readPreferences();
        caliperFraction = prefService.getDouble(getClass(), "caliperFraction", caliperFraction);
        exclusionBuffer = prefService.getInt(getClass(), "exclusionBuffer", exclusionBuffer);
        minPathsPerCell = prefService.getInt(getClass(), "minPathsPerCell", minPathsPerCell);
    }

    @Override
    protected void savePreferences() {
        super.savePreferences();
        prefService.put(getClass(), "caliperFraction", caliperFraction);
        prefService.put(getClass(), "exclusionBuffer", exclusionBuffer);
        prefService.put(getClass(), "minPathsPerCell", minPathsPerCell);
    }

    @Override
    protected void applyDefaults() {
        super.applyDefaults();
        somaStrategyChoice = STRAT_AUTO;
        tunedZSlice = NO_PLANE;
        caliperFraction = 0.5;
        exclusionBuffer = 5;
        minPathsPerCell = 2;
        updateSomaStatus(true);
    }

    protected void runMultiSoma() {
        try {
            chosenImp = getImgFromImgChoice();
            if (chosenImp == null || abortRun) return;

            status("Running multi-soma GWDT tracing...", false);

            // Step 1: Get somas, either from seeds, bookmarks/markers or full auto-detection
            setStatus("Detecting somata...");
            final boolean fromSeeds = STRAT_SEEDS.equals(somaStrategyChoice);
            final boolean seedFromMarkers = STRAT_BOOKMARKS.equals(somaStrategyChoice);
            final List<SomaUtils.SomaResult> somas;
            if (fromSeeds) {
                somas = somasFromSeeds(chosenImp); // reports any problem
                if (somas == null) return;
            } else if (seedFromMarkers) {
                final List<long[]> seeds = getPixelPositionsOfBookmarks(true);
                if (seeds.isEmpty()) {
                    error((snt.isStreamMode())
                            ? "No markers found. Place one marker (\"M\" key) per soma in the viewer, then re-run."
                            : "No bookmarks found. Add one bookmark per soma (Shift+B, or right-click on the "
                                    + "image) in the Bookmarks pane, then re-run.");
                    return;
                }
                // Use the ImgPlus overload (not the RAI one): it is Z-aware per-seed, whereas the RAI version is 2D
                // only! and would silently discard each seed's Z
                somas = SomaUtils.detectSomasAt(chosenImp, seeds);
                if (somas.isEmpty()) {
                    error("Could not detect a soma at any marker location. Try adjusting the threshold, " +
                            "or check that markers sit over bright somata.");
                    return;
                }
                SNTUtils.log("Detected " + somas.size() + " soma(s) at " + seeds.size() + " marker(s)");
            } else {
                SNTUtils.log("Soma detection: " + somaSummary());
                final double[] spacing = ImgUtils.getSpacing(chosenImp);
                final double avgXYSpacing = (spacing[0] + spacing[1]) / 2.0;
                final double minRadiusPx = (minSomaRadius > 0) ? minSomaRadius / avgXYSpacing : 0;
                final double minDistancePx = (minSomaDistance > 0) ? minSomaDistance / avgXYSpacing
                        : (minSomaDistance < 0) ? -1 : 0;
                // The plane chosen in the tuning wizard, otherwise the displayed slice (max projection in Stream mode)
                final int zSlice = (tunedZSlice != NO_PLANE) ? tunedZSlice
                        : (snt.getImagePlus() != null) ? snt.getImagePlus().getZ() - 1 : -1;
                // zSlice < 0 on a 3D image makes detectAllSomas() compute a max-intensity projection
                // across every Z-plane: on a lazily-loaded Stream-mode volume that means touching the
                // entire dataset. Only warn here, right before the scan actually happens - not blindly
                // for every Stream-mode invocation of this command (see SNTUI#runAutotracingOnImage)
                if (zSlice < 0 && snt.isStreamMode() && chosenImp.numDimensions() > 2
                        && !getConfirmationEdtSafe(
                        "Detecting all somata on a streamed volume requires computing a max-intensity "
                                + "projection across the entire dataset, which can take a long time "
                                + "depending on dataset size and network/disk speed. Continue?",
                        "Run on Streamed Image?")) {
                    resetUI();
                    return;
                }
                somas = SomaUtils.detectAllSomas(chosenImp, somaThreshold, zSlice, minRadiusPx, minDistancePx);
                if (somas.isEmpty()) {
                    error("No somata detected. Try adjusting the soma threshold or the min. soma radius.");
                    return;
                }
                SNTUtils.log("Detected " + somas.size() + " soma(s)");
            }

            // Step 2: Configure tracer (shared parameters from parent + multi-soma specific)
            final AbstractGWDTTracer<?> tracer = createAndConfigureTracer(chosenImp);
            if (tracer == null) return;
            tracer.setCaliperFraction(caliperFraction);
            tracer.setTracedRegionBuffer(exclusionBuffer);
            if (fromSeeds || seedFromMarkers) {
                // Seeds are user-curated: skip the NMS/top-N reduction meant for blind auto-detection.
                // See SomaUtils.detectSomasAt()
                tracer.setAutoFilter(false);
            }

            // Step 3: Trace all cells
            List<Tree> trees = tracer.traceMultiSoma(somas);
            if (trees == null || trees.isEmpty()) {
                error("No paths could be extracted. Check parameters and re-run.");
                return;
            }

            // Step 4: Filter out failed traces
            if (minPathsPerCell > 1) {
                trees = TreeUtils.filterBySize(trees, minPathsPerCell, -1);
            }
            if (trees.isEmpty()) {
                error("All traced cells were filtered out. Try lowering 'Min. paths per cell'.");
                return;
            }

            applyWorldOriginOffsetIfAny(trees);
            handleTracedTrees(trees);
            savePreferences();

        } catch (final java.util.concurrent.CancellationException ce) {
            // Expected outcome of user-requested cancellation (SNTUI abort/exit); not an error
            SNTUtils.log("Multi-soma GWDT tracing cancelled: " + ce.getMessage());
            resetUI();
        } catch (final Throwable ex) {
            SNTUtils.error(ex);
            error("An exception occurred. " + GuiUtils.consoleHint() + ".");
        } finally {
            setStatus(null);
        }
    }

    // The seeds that define somata: the selected ones or, if none is selected, all those visible (i.e., within the
    // confidence range of the Seeds tab). Selecting rows is thus optional: it only narrows the choice
    private List<SeedPoint> seedCandidates() {
        final SeedOverlay overlay = (snt == null) ? null : snt.getSeedOverlay();
        if (overlay == null || overlay.isEmpty()) return new ArrayList<>();
        final Set<SeedPoint> selected = overlay.getSelectedSeeds();
        return (selected.isEmpty()) ? overlay.filtered()
                : overlay.list().stream().filter(selected::contains).toList();
    }

    // Describes why the strategy chosen has no input (null if it does)
    private String strategyProblem() {
        if (STRAT_SEEDS.equals(somaStrategyChoice)) {
            final SeedOverlay overlay = snt.getSeedOverlay();
            if (overlay == null || overlay.isEmpty()) {
                return "The Seeds source requires seeds, but there are none. Create them (e.g., with "
                        + "Detect Soma(s)... and Output type: Seed point), or choose another soma source.";
            }
            if (seedCandidates().isEmpty()) {
                return "No seeds are visible. Check the confidence range in the Seeds tab, or select some seeds.";
            }
        } else if (STRAT_BOOKMARKS.equals(somaStrategyChoice) && getPixelPositionsOfBookmarks(true).isEmpty()) {
            return (snt.isStreamMode())
                    ? "No markers found. Place one marker (\"M\" key) per cell in the viewer, then re-run."
                    : "No bookmarks found. Add one bookmark per cell (Shift+B, or right-click on the "
                    + "image) in the Bookmarks pane, then re-run.";
        }
        return null;
    }

    /**
     * Checks that the strategy chosen has input (e.g., that there are seeds if the seeds strategy is chosen). To be
     * called before closing the prompt: if there is a problem it is reported without closing it, so that the
     * settings are not lost
     *
     * @return true if the command can proceed
     */
    protected boolean checkStrategyInput() {
        final String problem = strategyProblem();
        if (problem == null) return true;
        if (ui != null) ui.error(problem);
        else msg(problem, "Invalid Soma Source");
        return false;
    }

    // Somata at the selected seeds (all visible seeds if none is selected). Tracing only needs locations: seeds are
    // used as they are, regardless of the channel they were detected on. Returns null (after reporting it) if
    // there are no usable seeds
    private List<SomaUtils.SomaResult> somasFromSeeds(final ImgPlus<?> img) {
        final List<SeedPoint> candidates = seedCandidates();
        final String problem = strategyProblem();
        if (problem != null) {
            error(problem);
            return null;
        }
        // Seeds are in world coordinates: undo the offset of the data (non-zero in Stream mode) and spacing
        final double[] spacing = ImgUtils.getSpacing(img);
        final double[] offset = snt.getWorldOriginOffset();
        final boolean is3D = img.numDimensions() > 2;
        final double avgXYSpacing = (spacing[0] + spacing[1]) / 2.0;
        final List<SomaUtils.SomaResult> somas = new ArrayList<>(candidates.size());
        for (final SeedPoint seed : candidates) {
            final long x = Math.round((seed.x - offset[0]) / spacing[0]);
            final long y = Math.round((seed.y - offset[1]) / spacing[1]);
            final long z = (is3D) ? Math.round((seed.z - offset[2]) / spacing[2]) : -1;
            if (x < 0 || y < 0 || x >= img.dimension(0) || y >= img.dimension(1)
                    || (is3D && (z < 0 || z >= img.dimension(2)))) continue;
            somas.add(SomaUtils.pointSoma(x, y, (int) z, (seed.radius > 0) ? seed.radius / avgXYSpacing : 0));
        }
        if (somas.isEmpty()) {
            error("None of the " + candidates.size() + " seed(s) lies within the image being traced. "
                    + "Check that they were created on the same image/region.");
            return null;
        }
        final int nSelected = snt.getSeedOverlay().getSelectedSeeds().size();
        final String msg = String.format("Tracing from %d seed(s): %s", somas.size(),
                (nSelected > 0) ? "selected only" : "all visible (none selected)");
        SNTUtils.log(msg);
        status(msg, true);
        return somas;
    }
}
