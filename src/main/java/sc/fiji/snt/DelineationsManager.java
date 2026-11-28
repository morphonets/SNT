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

package sc.fiji.snt;

import ij.ImagePlus;
import ij.gui.Roi;
import ij.gui.ShapeRoi;
import ij.plugin.frame.RoiManager;
import net.imagej.ImgPlus;
import net.imglib2.Cursor;
import net.imglib2.RandomAccess;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.img.Img;
import net.imglib2.type.numeric.RealType;
import net.imglib2.type.numeric.real.FloatType;
import sc.fiji.snt.analysis.*;
import sc.fiji.snt.analysis.detection.DetectorUtils;
import sc.fiji.snt.annotation.BrainAnnotation;
import sc.fiji.snt.gui.GuiUtils;
import sc.fiji.snt.gui.IconFactory;
import sc.fiji.snt.gui.OntologyBrowser;
import sc.fiji.snt.util.*;

import com.formdev.flatlaf.extras.components.FlatTextField;

import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.File;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Implements the <i>Delineation Analysis</i> pane.
 *
 * @author Tiago Ferreira
 */
public class DelineationsManager {

    static { net.imagej.patcher.LegacyInjector.preinit(); } // required for _every_ class that imports ij. classes

    private static final int DEF_N = 10;
    private static final int MAX_LABEL_IMAGE_CLASSES = 500;
    private static final Color DEF_COLOR = Color.GRAY;
    private static final String HIERARCHY_SEPARATOR = ":";
    private static final String UNAFFECTED_LABEL = "Unaffected paths";
    private static final String NON_DELINEATED_LABEL = "Non-delineated";
    private final SNTUI sntui;
    private final PathAndFillManager pafm;
    private final List<Delineation> delineations;
    private final JPanel delineationsPanel;
    private Color fallbackColor;
    private SNTTable table;
    private OntologyBrowser ontologyBrowser;

    /** Label image stored as ImgLib2 RAI (integer-valued, 0 = background). */
    private RandomAccessibleInterval<? extends RealType<?>> labelRAI;
    /** Pixel spacing [x, y, z] from the label image, for calibrated EDT. */
    private double[] labelSpacing;
    /** Maps each Delineation label (internal) to the original label-image value. */
    private Map<Long, Integer> delineationToImageLabel;

    public DelineationsManager(final SNTUI sntui) {
        this.sntui = sntui;
        pafm = sntui.plugin.getPathAndFillManager();
        fallbackColor = DEF_COLOR;
        delineationsPanel = new JPanel();
        delineationsPanel.setLayout(new BoxLayout(delineationsPanel, BoxLayout.Y_AXIS));
        delineations = new ArrayList<>(DEF_N);
        initializeDefaultPanel(DEF_N);
    }

    private void initializeDefaultPanel(final int n) {
        final Color[] colors = defaultDelineationColors(n);
        for (int i = 1; i <= n; i++) {
            final Delineation delineation = new Delineation(i, colors[i - 1]);
            delineations.add(delineation);
            delineationsPanel.add(delineation.getWidget());
        }
    }
    private Color[] defaultDelineationColors(final int n) {
        return ColorMaps.glasbeyColorsAWT(n);
    }

    private String panelHeading() {
        return String.format(
                """
                        Delineations allow measuring proportions of paths within other structures defined by ROIs, \
                        label images, or neuropil annotations (e.g., cortical layers, biomarkers, or counterstaining landmarks). \
                        
                        
                        To create a ROI-based delineation: Right-click on %s and pause SNT. Then, create an area ROI \
                        and click on an unset "Assign" button. Alternatively, use the "Import Delineations" button.
                        """, (sntui.plugin.isStreamMode()) ? "a materialized crop" : "the image");
    }

    protected JPanel getPanel() {
        final JPanel container = SNTUI.InternalUtils.initTab();
        final GridBagConstraints gbc = GuiUtils.defaultGbc();
        gbc.fill = GridBagConstraints.BOTH;
        SNTUI.InternalUtils.addSeparatorWithURL(container, "Delineations:",
                "https://imagej.net/plugins/snt/delineations", true, gbc, false);
        gbc.gridy++;
        gbc.weighty = 0.1;
        container.add(GuiUtils.longSmallMsg(panelHeading(), container), gbc);
        gbc.weighty = 0.5;
        final JScrollPane sp = new JScrollPane(delineationsPanel);
        sp.setMinimumSize(delineationsPanel.getPreferredSize());
        sp.setBorder(null);
        gbc.gridy++;
        container.add(sp, gbc);
        gbc.gridy++;
        gbc.weighty = 0.1;
        container.add(outsideColorAndAddMoreEntriesWidget(), gbc);
        gbc.insets = new Insets(5, 0, 5, 0);
        gbc.gridy++;
        container.add(bottomToolBar(), gbc);
        return container;
    }

    private JToolBar outsideColorAndAddMoreEntriesWidget() {
        final JToolBar toolbar = new JToolBar();
        final JButton addButton = new JButton(IconFactory.buttonIcon(IconFactory.GLYPH.PLUS, 1.1f));
        addButton.setToolTipText("Add new entries");
        toolbar.add(addButton);
        toolbar.add(Box.createHorizontalStrut(5));
        addButton.addActionListener(e -> {
            final Double n = sntui.guiUtils.getDouble(
                    String.format("Currently there are %d categories. How many new entries should be added?", delineations.size()),
                    "Add Entries", 1);
            if (n == null) return;
            if (Double.isNaN(n) || n < 1 || n > 1000) // arbitrary limit to avoid overloading the GUI
                sntui.guiUtils.error("Invalid number of entries. A value between 1 and 1000 is expected.");
            else
                addToCapacity(n.intValue());
        });
        final JButton sortButton = new JButton(IconFactory.buttonIcon(IconFactory.GLYPH.SORT, 1.1f));
        sortButton.setToolTipText("Sort entries alphabetically");
        toolbar.add(sortButton);
        toolbar.add(Box.createHorizontalStrut(5));

        final JButton mergeButton = new JButton(IconFactory.buttonIcon('\uf247', true, IconFactory.defaultColor()));
        mergeButton.setToolTipText("Merge two or more delineations into one");
        toolbar.add(mergeButton);
        mergeButton.addActionListener(e -> {
            if (noAssignmentsExistError()) return;
            final String[] choices = delineations.stream().filter(d -> d.roi != null).map(d -> d.name).toArray(String[]::new);
            if (choices.length < 2) {
                sntui.guiUtils.error("At least two delineations with assignments are required for merging.");
                return;
            }
            final List<String> chosenChoices = sntui.guiUtils.getMultipleChoices("Select categories to merge", choices, null);
            if (chosenChoices == null || chosenChoices.size() < 2) {
                if (chosenChoices != null && chosenChoices.size() == 1)
                    sntui.guiUtils.error("At least two delineations must be selected for merging.");
                return;
            }
            final Delineation template = getDelineation(chosenChoices.getFirst());
            final List<Delineation> toDelete = chosenChoices.stream().skip(1).map(this::getDelineation).toList();
            template.rename(chosenChoices.toString());
            mergeDelineations(template, toDelete);
        });
        toolbar.add(Box.createHorizontalGlue());
        toolbar.addSeparator();

        final String[] colorSchemeChoices = {"Distinct", "Fire", "Ice", "Plasma", "Spectrum", "Viridis"};
        final String lastColorScheme = sntui.getPrefs().get("snt.dmColorScheme", "Distinct");
        final Consumer<String> applyColorSchemeChoice = choice -> {
            sntui.getPrefs().set("snt.dmColorScheme", choice);
            final int n = Math.min(256, delineations.size());
            final Color[] colors = "Distinct".equals(choice)
                    ? defaultDelineationColors(n)
                    : ColorMaps.discreteColorsAWT(ColorMaps.get(choice), n);
            applyColorScheme(colors);
        };
        final JMenuItem colorSchemeResetItem = new JMenuItem("Reset Color Scheme", IconFactory.menuIcon(IconFactory.GLYPH.UNDO));
        colorSchemeResetItem.setToolTipText("Reset color scheme");
        colorSchemeResetItem.addActionListener(e -> applyColorScheme(defaultDelineationColors(Math.min(256, delineations.size()))));
        final GuiUtils.Buttons.OptionsButton colorSchemeButton = GuiUtils.Buttons.ColorTableButton(
                1.1f, applyColorSchemeChoice, colorSchemeChoices, lastColorScheme, colorSchemeResetItem);
        colorSchemeButton.setToolTipText("Change color scheme");
        toolbar.add(colorSchemeButton);


        final JToggleButton directEditingButton = new JToggleButton();
        IconFactory.assignIcon(directEditingButton, IconFactory.GLYPH.PEN, IconFactory.GLYPH.PEN, 1.1f);
        directEditingButton.setToolTipText("Enable directly editing of labels");
        toolbar.add(directEditingButton);
        directEditingButton.addItemListener(e -> delineations.forEach(d -> d.field.editButton.setSelected(directEditingButton.isSelected())));
        final JButton labelsUndoButton = GuiUtils.Buttons.undo("Reset all labels");
        labelsUndoButton.addActionListener(e -> {
            if (!sntui.guiUtils.getConfirmation("Reset all labels?", "Reset?")) return;
            for (final Delineation delineation : delineations) {
                delineation.rename(delineation.field.defaultLabel());
                delineation.field.editButton.setSelected(false);
            }
            directEditingButton.setSelected(false);
        });
        toolbar.add(labelsUndoButton);
        toolbar.addSeparator();
        toolbar.add(Box.createHorizontalGlue());

        sortButton.addActionListener(e -> {
            delineations.sort((d1, d2) -> {
                final String name1 = (d1.name == null) ? "" : d1.name;
                final String name2 = (d2.name == null) ? "" : d2.name;
                final boolean def1 = name1.toLowerCase().startsWith("delineation");
                final boolean def2 = name2.toLowerCase().startsWith("delineation");
                if (def1 && def2) return Long.compare(d1.label, d2.label);
                return name1.compareToIgnoreCase(name2);
            });
            directEditingButton.setSelected(false);
            delineationsPanel.removeAll();
            delineations.forEach( del -> {
                del.field.editButton.setSelected(false);
                delineationsPanel.add(del.getWidget());
            });
            delineationsPanel.revalidate();
            delineationsPanel.repaint();
        });

        final JLabel label = new JLabel("Non-delineating color:");
        label.setToolTipText("Fallback color for non-delineated sections");
        toolbar.add(label);
        final JButton fColorButton = new JButton(IconFactory.accentIcon(fallbackColor, true));
        fColorButton.setToolTipText(label.getToolTipText());
        fColorButton.addActionListener(e -> {
            final Color newColor = sntui.guiUtils.getColor("Non-delineated Color", fallbackColor, (String[]) null);
            if (newColor == null || newColor.equals(fallbackColor)) return;
            final Delineation delineation = getDelineation(newColor);
            if (delineation != null) {
                sntui.guiUtils.error("Color is already used by " + delineation.name + ".");
                return;
            }
            setAndApplyFallbackColor(newColor, fColorButton);
        });
        toolbar.add(fColorButton);
        final JButton fColorUndoButton = GuiUtils.Buttons.undo();
        fColorUndoButton.addActionListener(e -> {
            fallbackColor = DEF_COLOR;
            setAndApplyFallbackColor(fallbackColor, fColorButton);
        });
        toolbar.add(fColorUndoButton);
        return toolbar;
    }

    private void applyColorScheme(final Color[] colors256) {
        int colorIdx = 0;
        for (final Delineation d : delineations) {
            if (colorIdx > 255) colorIdx = 0;
            d.color = colors256[colorIdx++];
            d.colorChanged(true, false);
        }
        sntui.plugin.updateAllViewers();
    }

    private void expandCapacityTo(final int n) {
        if (n > delineations.size()) addToCapacity(n - delineations.size());
    }

    private void addToCapacity(final int n) {
        final int currentN = delineations.size();
        final Color[] colors = defaultDelineationColors(Math.min(256, currentN + n));
        final long lastLabel = delineations.stream().mapToLong(d -> d.label).max().orElse(0);
        int colorIdx = 0;
        for (int i = 0; i < n; i++) {
            final Delineation del = new Delineation(lastLabel + i + 1, colors[colorIdx++]);
            delineations.add(del);
            delineationsPanel.add(del.getWidget());
            if (colorIdx > 255) colorIdx = 0;
        }
        delineationsPanel.revalidate();
        delineationsPanel.repaint();
    }

    private void setAndApplyFallbackColor(final Color newFallbackColor, final AbstractButton fallbackColorButton) {
        fallbackColor = newFallbackColor;
        fallbackColorButton.setIcon(IconFactory.accentIcon(fallbackColor, true));
        delineations.forEach(d -> d.colorChanged(false, false));
        sntui.plugin.updateAllViewers();
    }

    private List<Roi> getValidDelineationROIs() {
        return delineations.stream().map(d -> d.roi).filter(roi -> roi !=null && roi != Delineation.DUMMY_ROI).toList();
    }

    private Map<String, List<Path>> getLabeledGroups(final List<Path> paths) {
        final Map<Long, List<Path>> pathGroups = new HashMap<>();
        final List<Path> nonDelineatedSections = new ArrayList<>();
        final List<Path> unaffectedPaths = new ArrayList<>();
        for (final Path p : paths) {
            if (!pathHasDelineationLabels(p)) {
                unaffectedPaths.add(p);
                continue;
            }
            final List<int[]> indices = findGroupIndices(p);
            for (final int[] index : indices) {
                final Path section = p.getSection(index[0], index[1]);
                final long label = (long) section.getNodeValue(0);
                if (label < 0) {
                    pathGroups.putIfAbsent(label, new ArrayList<>());
                    pathGroups.get(label).add(section);
                } else {
                    nonDelineatedSections.add(section);
                }
            }
        }
        final Map<String, List<Path>> result = new TreeMap<>(Comparator.naturalOrder());
        pathGroups.forEach((label, sections) -> {
            final Delineation del = getDelineation(label);
            final String header = (del == null) ? "Unknown" : del.name;
            result.put(header, sections);
        });
        if (!nonDelineatedSections.isEmpty())
            result.put(NON_DELINEATED_LABEL, nonDelineatedSections);
        if (!unaffectedPaths.isEmpty())
            result.put(UNAFFECTED_LABEL, unaffectedPaths);
        return result;
    }

    /**
     * Returns the hierarchy depth of a delineation name using the {@code :}
     * separator. E.g., {@code "Cortex:L1:proximal"} has depth 3.
     */
    private static int hierarchyDepth(final String name) {
        if (name == null || !name.contains(HIERARCHY_SEPARATOR)) return 1;
        return name.split(HIERARCHY_SEPARATOR, -1).length;
    }

    /**
     * Returns the prefix of a hierarchical delineation name truncated to the
     * given level. E.g., {@code hierarchyPrefix("Cortex:L1:proximal", 2)}
     * returns {@code "Cortex:L1"}.
     */
    private static String hierarchyPrefix(final String name, final int level) {
        if (name == null || !name.contains(HIERARCHY_SEPARATOR)) return name;
        final String[] parts = name.split(HIERARCHY_SEPARATOR, -1);
        final int n = Math.min(level, parts.length);
        return String.join(HIERARCHY_SEPARATOR, Arrays.copyOf(parts, n));
    }

    /**
     * Returns the maximum hierarchy depth across all assigned delineations.
     */
    private int maxHierarchyDepth() {
        return delineations.stream()
                .filter(d -> d.roi != null)
                .mapToInt(d -> hierarchyDepth(d.name))
                .max().orElse(1);
    }

    /**
     * Re-groups a path-group map by truncating hierarchical names to the
     * specified level. Non-delineated and unaffected labels pass through
     * unchanged.
     */
    private static Map<String, List<Path>> regroupByLevel(
            final Map<String, List<Path>> pathGroups, final int level) {
        final Map<String, List<Path>> result = new TreeMap<>(Comparator.naturalOrder());
        pathGroups.forEach((label, sections) -> {
            if (UNAFFECTED_LABEL.equals(label) || NON_DELINEATED_LABEL.equals(label)) {
                result.put(label, sections);
            } else {
                final String key = hierarchyPrefix(label, level);
                result.computeIfAbsent(key, k -> new ArrayList<>()).addAll(sections);
            }
        });
        return result;
    }

    /**
     * Prompts the user to select a hierarchy grouping level, if delineation
     * names use the {@code :} separator. Returns the chosen level, or -1 if
     * the user canceled.
     */
    private int promptForGroupingLevel() {
        final int maxDepth = maxHierarchyDepth();
        if (maxDepth <= 1) return maxDepth;
        final String[] levels = new String[maxDepth];
        for (int i = 0; i < maxDepth; i++)
            levels[i] = "Level " + (i + 1);
        levels[maxDepth - 1] += " (full)";
        final String choice = sntui.guiUtils.getChoice(
                "Delineation names contain hierarchical labels. Group by:",
                "Hierarchy Grouping", levels, levels[maxDepth - 1]);
        if (choice == null) return -1;
        for (int i = 0; i < levels.length; i++)
            if (levels[i].equals(choice)) return i + 1;
        return maxDepth;
    }

    private void measure() {
        if (sntui.noPathsError() || noAssignmentsExistError()) return;
        final int groupingLevel = promptForGroupingLevel();
        if (groupingLevel < 0) return;
        final List<Path> paths = pafm.getPaths();
        final boolean newTableNeeded = table == null;
        if (newTableNeeded)
            table = new SNTTable();
        else
            table.clear();
        Map<String, List<Path>> pathGroups = getLabeledGroups(paths);
        if (groupingLevel < maxHierarchyDepth())
            pathGroups = regroupByLevel(pathGroups, groupingLevel);
        // Track which label-image values have already been measured so we can
        // reuse the EDT when multiple delineations map to the same image label
        // (unlikely but possible after merges). Only one EDT is held at a time
        // to limit memory usage on large images.
        final int[] cachedLabelVal = {-1};
        final AtomicReference<Img<FloatType>> cachedEDT = new AtomicReference<>();

        pathGroups.forEach((label, sections) -> {
            final double length = sections.stream().mapToDouble(Path::getLength).sum();
            final double nNodes = sections.stream().mapToDouble(Path::size).sum();
            table.set("Total length", label, length);
            table.set("No. of nodes", label, nNodes);
            if (UNAFFECTED_LABEL.equals(label)) {
                final int nJunctions = sections.stream().mapToInt(p -> p.getChildren().size()).sum();
                table.set("No. of junctions", label, nJunctions);
                table.set("No. of paths", label, sections.size());
            } else {
                table.set("No. of junctions", label, getUniqueJunctionsCount(sections));
                table.set("No. of path sections", label, sections.size());
            }
            // Distance-to-boundary stats when label image is available
            if (labelRAI != null && delineationToImageLabel != null
                    && !UNAFFECTED_LABEL.equals(label)
                    && !NON_DELINEATED_LABEL.equals(label)) {
                final Delineation d = getDelineation(label);
                if (d != null && delineationToImageLabel.containsKey(d.label)) {
                    final int labelVal = delineationToImageLabel.get(d.label);
                    // Compute EDT only if we don't already have one for this label value
                    if (labelVal != cachedLabelVal[0]) {
                        cachedEDT.set(computeEDTForLabel(labelVal));
                        cachedLabelVal[0] = labelVal;
                    }
                    if (cachedEDT.get() != null) {
                        final double[] dists = sampleDistancesForPaths(sections, cachedEDT.get());
                        if (dists.length > 0) {
                            final DoubleSummaryStatistics stats = Arrays.stream(dists).summaryStatistics();
                            final long insideCount = Arrays.stream(dists).filter(v -> v == 0.0).count();
                            table.set("Mean dist. to boundary", label, stats.getAverage());
                            table.set("Min dist. to boundary", label, stats.getMin());
                            table.set("Max dist. to boundary", label, stats.getMax());
                            table.set("Fraction inside", label,
                                    (double) insideCount / dists.length);
                        }
                    }
                }
            }
        });
        cachedEDT.set(null); // release for GC
        table.fillEmptyCells(Double.NaN);
        if (pathGroups.size() > 1) table.summarize();
        if (newTableNeeded)
            table.show("SNT Delineation Analysis");
        else
            table.createOrUpdateDisplay();
        nonDelineationMappingWarning();
    }

    private void plotDistributionFromPrompt() {
        if (sntui.noPathsError() || noAssignmentsExistError()) return;
        final int groupingLevel = promptForGroupingLevel();
        if (groupingLevel < 0) return;
        final List<Path> paths = pafm.getPaths();
        final String[] lastChoices = sntui.getPrefs().get("snt.delineationMetric", "Path length,Boxplot").split(",");
        final String[] choices = sntui.guiUtils.getTwoChoices("Plot Distribution...",
                "Metric:", getApplicableMetrics(), lastChoices[0],
                "Plot type:", new String[]{"Boxplot", "Histogram (multi-series)", "Histogram (single-series montage)"}, lastChoices[1]);
        if (choices == null) return;
        try {
            sntui.getPrefs().set("snt.delineationMetric", choices[0] + "," + choices[1]);
            Map<String, List<Path>> pathGroups = getLabeledGroups(paths);
            if (groupingLevel < maxHierarchyDepth())
                pathGroups = regroupByLevel(pathGroups, groupingLevel);
            plotDistribution(choices[0], "Boxplot".equals(choices[1]), choices[1].contains("montage"), pathGroups);
        } catch (final IllegalArgumentException ex) {
            sntui.guiUtils.error("It was not possible to retrieve valid histogram data. It is likely that '"
                    + choices[0] + "' cannot be not be computed for current paths/delineations.");
            SNTUtils.error("Plotting error", ex);
        }
        nonDelineationMappingWarning();
    }

    private void plotDistribution(final String metric, final boolean boxplot, final boolean montage, final Map<String, List<Path>> pathGroups) {
        if (montage) {
            plotMontage(metric, pathGroups);
            return;
        }
        final GroupedTreeStatistics gStats = new GroupedTreeStatistics();
        pathGroups.forEach((label, sections) -> {
            if (PathStatistics.VALUES.equals(metric) && sntui.plugin.accessToValidImageData())
                new PathProfiler(new Tree(sections), sntui.plugin.getDataset()).assignValues();
            gStats.addGroup(List.of(new Tree(sections)), label);
        });
        try {
            if (boxplot) {
                gStats.getBoxPlot(metric).show();
            } else if (metric.toLowerCase().contains("angle")) {
                gStats.getPolarHistogram(metric).show();
            } else {
                gStats.getHistogram(metric).show();
            }
        } catch (final Exception ex) {
            SNTUtils.error("Error computing distributions", ex);
            sntui.guiUtils.error("Some data could not be computed. With debug mode active, check Console for details.");
        }
    }

    private void plotMontage(final String metric, final Map<String, List<Path>> pathGroups) {
        final boolean polar = metric.toLowerCase().contains("angle");
        final List<SNTChart> charts = new ArrayList<>();
        pathGroups.forEach((label, sections) -> {
            try {
                if (PathStatistics.VALUES.equals(metric) && sntui.plugin.accessToValidImageData())
                    new PathProfiler(new Tree(sections), sntui.plugin.getDataset()).assignValues();
                final PathStatistics stats = new PathStatistics(sections, label);
                final SNTChart chart = (polar) ? stats.getPolarHistogram(metric) : stats.getHistogram(metric);
                chart.setTitle(label);
                charts.add(chart);
            } catch (final Exception ex) {
                SNTUtils.error("Error computing distributions  " + label + ": " + sections.size() + " sections.", ex);
            }
        });
        SNTChart.combine(charts, true).show();
        if (charts.size() != pathGroups.size()) {
            sntui.guiUtils.error("Some distributions could not be computed. With debug mode active, check Console for details.");
        }
    }

    private int getUniqueJunctionsCount(final List<Path> sections) {
        final Set<PointInImage> uniqueJunctions = new HashSet<>();
        sections.forEach(section -> pafm.getPathFromID(section.getID()).getBranchPoints().forEach(junction -> {
            if (section.getNodeIndex(junction) != -1) uniqueJunctions.add(junction);
        }));
        return uniqueJunctions.size();
    }

    private JToolBar bottomToolBar() {
        final JToolBar toolbar = new JToolBar();
        final JButton impButton = GuiUtils.Buttons.OptionsButton(IconFactory.GLYPH.IMPORT, 1f, importMenu());
        impButton.setToolTipText("Import seeds");
        toolbar.add(impButton);
        final JButton expButton = GuiUtils.Buttons.OptionsButton(IconFactory.GLYPH.EXPORT, 1f, exportMenu());
        expButton.setToolTipText("Export seeds");
        toolbar.add(expButton);
        toolbar.addSeparator();
        toolbar.add(Box.createHorizontalGlue());
        toolbar.addSeparator();
        toolbar.add(optionsButton());
        toolbar.addSeparator();
        final JButton button2 = new JButton("Plot", IconFactory.buttonIcon(IconFactory.GLYPH.CHART, 1.1f));
        button2.addActionListener(e -> plotDistributionFromPrompt());
        toolbar.add(button2);
        toolbar.addSeparator();
        final JButton button3 = new JButton("Measure", IconFactory.buttonIcon(IconFactory.GLYPH.TABLE, 1.1f));
        button3.addActionListener(e -> measure());
        toolbar.add(button3);
        return toolbar;
    }

    private String[] getApplicableMetrics() {
        final List<String> choiceList = PathStatistics.getMetrics("safe");
        choiceList.remove(PathStatistics.INTER_NODE_DISTANCE_SQUARED); // redundant with internode distance
        choiceList.remove(PathStatistics.N_BRANCH_POINTS); // does not apply immediately to Path sections
        choiceList.remove(PathStatistics.N_SPINES); // Path sections inherit parent No. of Spines
        choiceList.remove(PathStatistics.PATH_N_SPINES);
        choiceList.remove(PathStatistics.PATH_SPINE_DENSITY);
        choiceList.remove(PathStatistics.PATH_EXT_ANGLE_REL); // Path sections have no parent
        if (!sntui.plugin.accessToValidImageData()) choiceList.remove(PathStatistics.VALUES);
        return choiceList.toArray(new String[0]);
    }

    private boolean noImagePlusAvailableError() {
        if (sntui.plugin.isStreamMode() && !sntui.plugin.isMaterializedCrop()) {
            sntui.guiUtils.error("No materialized crop is available.");
            return true;
        }
        if (!sntui.accessToValidImagePlus()) {
            sntui.guiUtils.error("No image is available.");
            return true;
        }
        return false;
    }

    private boolean noAssignmentPossible(final Delineation del) {
        if (sntui.noPathsError() || noImagePlusAvailableError()) return true;
        if (del.name == null || del.name.trim().isEmpty()) {
            sntui.guiUtils.error("Delineation name cannot be empty.");
            return true;
        }
        return false;
    }

    private Delineation getDelineation(final Roi roi) {
        if (roi == null || roi == Delineation.DUMMY_ROI) return null;
        for (final Delineation d : delineations)
            if (roi.equals(d.roi)) return d;
        return null;
    }

    private Delineation getDelineation(final long negativeLabel) {
        for (final Delineation d : delineations)
            if (negativeLabel == -d.label) return d;
        return null;
    }

    private Delineation getDelineation(final Color color) {
        if (color == null) return null;
        for (final Delineation d : delineations)
            if (color.equals(d.color)) return d;
        return null;
    }
    private Delineation getDelineation(final String name) {
        if (name == null) return null;
        for (final Delineation d : delineations)
            if (name.equals(d.name)) return d;
        return null;
    }

    /**
     * Imports delineations from a labels image, after checking dimensions and asking permission to
     * clear existing assignments. Errors are reported to the user. Must be called on the EDT.
     *
     * @param labelImp the labels image
     */
    void importLabelImagePrompted(final ImagePlus labelImp) {
        if (labelImp == null) return;
        // NB: not plugin.getImagePlus() != null -- that is null in Stream mode!
        if (sntui.plugin.isStreamMode()) {
            if (!labelsMatchStreamFrame(labelImp)) return;
        } else if (sntui.plugin.accessToValidImageData()) {
            final int[] fullDims = sntui.plugin.getFullImageDimensions();
            final boolean dimMatch = labelImp.getWidth() == fullDims[0]
                    && labelImp.getHeight() == fullDims[1]
                    && labelImp.getNSlices() == fullDims[2];
            if (!dimMatch && !sntui.guiUtils.getConfirmation(
                    "The label image dimensions (" + labelImp.getWidth() + "×"
                            + labelImp.getHeight() + "×" + labelImp.getNSlices()
                            + ") do not match the tracing image ("
                            + fullDims[0] + "×" + fullDims[1] + "×" + fullDims[2]
                            + "). Assignments may be incorrect. Proceed anyway?",
                    "Dimension Mismatch")) {
                return;
            }
        }
        if (!resetAuthorizedByUser()) return;
        final int n = importFromLabelImage(labelImp);
        if (n < 0)
            sntui.guiUtils.error("The selected image does not appear to be a valid "
                    + "labels/masks image. Expected: integer values with 0 as "
                    + "background. " + GuiUtils.consoleHint() + ".");
        else if (n == 0)
            sntui.guiUtils.error("No non-zero labels found in the image.");
        else
            sntui.guiUtils.centeredMsg(n + " label(s) imported as delineations. "
                            + "Distance-to-boundary metrics will be included in Measure output.",
                    "Labels Image Imported");
    }

    /**
     * In Stream mode, nodes are looked up in the pixel grid of the active canvas (see
     * {@link Path#getXUnscaledDouble(int)}): the full volume, or the materialized region once one is installed.
     * A labels image is thus only meaningful if it matches that grid. Unlike in classic mode, a mismatch is not
     * overridable, since nodes would be silently assigned to the wrong labels. Errors are reported to the user.
     *
     * @return true if the labels image matches the active canvas
     */
    private boolean labelsMatchStreamFrame(final ImagePlus labelImp) {
        final SNT snt = sntui.plugin;
        if (!snt.accessToValidImageData()) {
            sntui.guiUtils.error("No image data is available.");
            return false;
        }
        final int[] labels = { labelImp.getWidth(), labelImp.getHeight(), labelImp.getNSlices() };
        final ImagePlus region = snt.isMaterializedCrop() ? snt.getImagePlus() : null;
        if (region != null) {
            if (Arrays.equals(labels, new int[] { region.getWidth(), region.getHeight(), region.getNSlices() }))
                return true;
            final int[] full = snt.getFullImageDimensions();
            sntui.guiUtils.error("The labels image (" + dimsToString(labels) + ") does not match the materialized "
                    + "region (" + dimsToString(new int[] { region.getWidth(), region.getHeight(), region.getNSlices() })
                    + ")." + (Arrays.equals(labels, full) ? " It matches the full volume, but nodes are currently "
                    + "referenced to the region: use a labels image of the region, or restore the full volume first."
                    : ""));
            return false;
        }
        final int[] full = snt.getFullImageDimensions();
        if (Arrays.equals(labels, full)) return true;
        sntui.guiUtils.error("The labels image (" + dimsToString(labels) + ") does not match the streamed volume ("
                + dimsToString(full) + "). Materialize a region and use a labels image of that region, "
                + "or use a labels image of the full volume.");
        return false;
    }

    private static String dimsToString(final int[] dims) {
        return dims[0] + "x" + dims[1] + "x" + dims[2];
    }

    /**
     * Imports delineations from a labels image file (e.g., dropped on the GUI). The file is read in
     * the background and errors are reported to the user.
     *
     * @param file the labels image file
     */
    void importLabelImageFile(final File file) {
        if (sntui.noPathsError()) return;
        sntui.showStatus("Reading " + file.getName() + "...", true);
        new SwingWorker<ImagePlus, Void>() {

            @Override
            protected ImagePlus doInBackground() {
                return ImpUtils.open(file);
            }

            @Override
            protected void done() {
                try {
                    final ImagePlus imp = get();
                    if (imp == null) sntui.guiUtils.error("Could not open " + file.getName() + " as an image.");
                    else importLabelImagePrompted(imp);
                } catch (final InterruptedException | ExecutionException | RuntimeException ex) {
                    SNTUtils.error("Labels image import failed", ex);
                    sntui.guiUtils.error("Could not read " + file.getName() + ". " + GuiUtils.consoleHint() + ".");
                }
            }
        }.execute();
    }

    JPopupMenu importMenu() {
        final JPopupMenu menu = new JPopupMenu();
        GuiUtils.MenuItems.addSeparator(menu, "Import Delineations:", "https://imagej.net/plugins/snt/delineations#creating-delineations-from-atlas-annotations");
        JMenuItem jmi = new JMenuItem("From Atlas Annotations...", IconFactory.menuIcon(IconFactory.GLYPH.ATLAS));
        menu.add(jmi);
        jmi.setToolTipText("Import delineations from neuropil labels. Previous delineations will be overridden.");
        jmi.addActionListener(e -> delineateFromPrompt());

        jmi = new JMenuItem("From Labels/Masks Image...", IconFactory.menuIcon(IconFactory.GLYPH.TAG));
        menu.add(jmi);
        jmi.setToolTipText("Import delineations from a labels/masks image (e.g., from Weka, Labkit, cellpose).\n" +
                "Each non-zero label becomes a delineation.");
        jmi.addActionListener(e -> {
            if (sntui.noPathsError()) return;
            final ImagePlus labelImp = getLabelImage();
            if (labelImp == null) return;
            importLabelImagePrompted(labelImp);
        });

        jmi = new JMenuItem("From ROI Manager's ROIs...", IconFactory.menuIcon(IconFactory.GLYPH.LIST_ALT));
        menu.add(jmi);
        jmi.addActionListener(e -> {
            final RoiManager rm = RoiManager.getInstance2();
            if (rm == null || rm.getCount() == 0) {
                sntui.guiUtils.error("The ROI Manager is either closed or empty.");
                return;
            }
            final Roi[] allRois = rm.getRoisAsArray();
            final List<Roi> rois = Arrays.stream(allRois).filter(Roi::isArea).toList();
            if (rois.isEmpty()) {
                sntui.guiUtils.error("The ROI Manager does not contain area ROIs. "
                        + "Delineations require closed regions (polygons, ovals, freehand/traced areas, etc.).");
                return;
            }
            final int skipped = allRois.length - rois.size();
            if (skipped > 0) {
                SNTUtils.log("Delineations: skipped " + skipped + " non-area ROI(s) from ROI Manager");
            }
            if (!resetAuthorizedByUser()) return;
            final int n = load(rois);
            if (n == rois.size()) {
                sntui.guiUtils.centeredMsg(rois.size() + " assignment(s) imported from ROI Manager.",
                        "Delineations Imported");
            } else {
                sntui.guiUtils.centeredMsg(String.format("%d assignment(s) imported from ROI Manager. " +
                                "%d ROI(s) were not associated with any paths.", rois.size(), (rois.size()-n)),
                        "Delineations Imported");
            }
        });
        return menu;
    }

    JPopupMenu exportMenu() {
        final JPopupMenu menu = new JPopupMenu();
        GuiUtils.MenuItems.addSeparator(menu, "Export Delineations:", "https://imagej.net/plugins/snt/delineations#exporting-delineations-as-label-images");
        JMenuItem jmi = new JMenuItem("To Labels/Mask Image", IconFactory.menuIcon(IconFactory.GLYPH.EXPORT));
        jmi.setToolTipText("Rasterize delineation assignments as a tube-filled labels image using node radii.");
        jmi.addActionListener(e -> {
            if ( !(sntui.noPathsError() || noAssignmentsExistError()) ) showLabels();
        });
        menu.add(jmi);
        jmi = new JMenuItem("To ROI Manager", IconFactory.menuIcon(IconFactory.GLYPH.EXPORT));
        jmi.addActionListener(e -> {
            final List<Roi> rois = getValidDelineationROIs();
            if (rois.isEmpty())
                sntui.guiUtils.error("No ROI-based delineations to export.");
            else
                toRoiManager(rois);
        });
        menu.add(jmi);
        return menu;
    }

    /** Guards against launching concurrent label rasterizations (can be heavy for some images)  */
    private volatile boolean rasterizingLabels;

    private void showLabels() {
        if (rasterizingLabels) {
            sntui.showStatus("Label rasterization already in progress...", true);
            return;
        }
        // Set up the rasterizer on the EDT (getScaledRaster shows a modal dialog)
        final ImagePlus refImp = sntui.accessToValidImagePlus() ? sntui.plugin.getImagePlus() : null;
        final Tree tree = new Tree(pafm.getPaths());
        TreeToRaster rasterizer = new TreeToRaster(tree);
        if (refImp != null) {
            // an image exists. Resolution is fixed by the image; only prompt for radius scaling
            tree.assignImage(refImp);
            rasterizer.setReferenceBounds(refImp);
            final Double mult = sntui.guiUtils.getDouble("Radius multiplier for the label tubes:",
                    "Radius Scaling", rasterizer.getRadiusScale());
            if (mult == null) return; // user canceled
            if (Double.isNaN(mult) || mult <= 0) {
                sntui.guiUtils.error("Invalid radius multiplier. Must be > 0.");
                return;
            }
            rasterizer.setRadiusScale(mult);
        } else {
            // No image. Large data may be present. Ask for downsampling factor and radius scaling
            rasterizer = getScaledRaster(rasterizer);
            if (rasterizer == null) return; // user canceled or invalid input
        }

        // Rasterization can be slow and memory-heavy, so run it off the EDT to keep the UI responsive;
        // show/report the result back on the EDT
        final TreeToRaster raster = rasterizer; // effectively final for the worker
        final boolean hadRef = refImp != null;
        rasterizingLabels = true;
        final int prevState = sntui.getState();
        sntui.changeState(SNTUI.RUNNING_CMD);
        sntui.showStatus("Rasterizing delineation labels...", false);
        new SwingWorker<ImagePlus, Void>() {
            @Override
            protected ImagePlus doInBackground() {
                return raster.rasterizeNodeValueLabels();
            }

            @Override
            protected void done() {
                rasterizingLabels = false;
                try {
                    final ImagePlus labelImp = get();
                    labelImp.setTitle("Delineation Labels");
                    labelImp.show();
                    sntui.showStatus("Delineation labels created.", true);
                } catch (final Exception ex) {
                    final Throwable cause = (ex instanceof java.util.concurrent.ExecutionException
                            && ex.getCause() != null) ? ex.getCause() : ex;
                    if (cause instanceof OutOfMemoryError) {
                        sntui.guiUtils.error(SNTUtils.reportOutOfMemory("rasterizing delineation labels",
                                hadRef ? null : "Increase voxel size and retry", cause, false));
                    } else {
                        sntui.guiUtils.error("An error occurred. " + GuiUtils.consoleHint());
                        SNTUtils.error("Rasterization of delineation labels failed", cause);
                    }
                    sntui.showStatus("Label rasterization failed.", true);
                } finally {
                    sntui.changeState(prevState);
                }
            }
        }.execute();
    }

    private TreeToRaster getScaledRaster(final TreeToRaster treeToRaster) {
        final Number[] pos = sntui.guiUtils.getThreeNumbers("",
                "Resolution & Scale of Rasterized Labels",
                new Number[]{treeToRaster.getLateralRes(), treeToRaster.getAxialRes(), treeToRaster.getRadiusScale()},
                new String[]{"Voxel XY size", "Voxel depth (0 for 2D image)", "Radius multiplier"}, 3);
        if (pos == null) {
            return null; // user pressed cancel
        }
        final double lateral = pos[0].doubleValue();
        final double axial = pos[1].doubleValue();
        final double radiusMult = pos[2].doubleValue();
        // Lateral size must be strictly positive; axial may be 0 (2D rastering); multiplier must be > 0
        if (Double.isNaN(lateral) || lateral <= 0 || Double.isNaN(axial) || axial < 0
                || Double.isNaN(radiusMult) || radiusMult <= 0) {
            sntui.guiUtils.error("Invalid values. Lateral (XY) must be > 0; axial (Z) must be >= 0 (0 = 2D); "
                    + "radius multiplier must be > 0.");
            return null;
        }
        treeToRaster.setLateralRes(lateral);
        treeToRaster.setAxialRes(axial);
        treeToRaster.setRadiusScale(radiusMult);
        return treeToRaster;
    }

    JButton optionsButton() {
        final JButton optionsButton = GuiUtils.Buttons.options();
        optionsButton.setFocusable(false);
        optionsButton.setToolTipText("Options");
        final JPopupMenu optionsMenu = new JPopupMenu();

        GuiUtils.MenuItems.addSeparator(optionsMenu, "Rendering of Delineated Paths:", "https://imagej.net/plugins/snt/delineations#editing-delineations");
        JMenuItem jmi = new JMenuItem("Restore Pre-Delineation Colors", IconFactory.menuIcon(IconFactory.GLYPH.UNDO));
        jmi.addActionListener(e -> removeDelineationColorsFromAllPaths(false));
        optionsMenu.add(jmi);
        jmi = new JMenuItem("(Re)Apply Delineation Colors", IconFactory.menuIcon(IconFactory.GLYPH.REDO));
        jmi.addActionListener(e -> {
            delineations.forEach(d -> d.colorChanged(false,false));
            sntui.plugin.updateAllViewers();
        });
        optionsMenu.add(jmi);
        GuiUtils.MenuItems.addSeparator(optionsMenu, "Reset:", "https://imagej.net/plugins/snt/delineations#editing-delineations");
        jmi = new JMenuItem("Rebuild Assignments", IconFactory.menuIcon(IconFactory.GLYPH.FIRST_AID));
        jmi.addActionListener(e -> {
            if (delineations.stream().allMatch(d -> d.roi == null)) {
                reset();
                sntui.showStatus("Assignments reset.", true);
                return;
            }
            if (noAssignmentsExistError()) return;
            rebuildAssigments();
            sntui.showStatus("Assignments rebuilt.", true);
        });
        optionsMenu.add(jmi);
        jmi = new JMenuItem("Delete All Assignments...", IconFactory.menuIcon(IconFactory.GLYPH.TRASH));
        jmi.addActionListener(e -> {
            final List<Path> fallbackColorPaths = getFallbackColorPaths();
            if (fallbackColorPaths.isEmpty() && noAssignmentsExistError()) return;
            if (sntui.guiUtils.getConfirmation("Are you sure you want to remove all delineations?", "Remove All?")) {
                fallbackColorPaths.forEach(p -> p.setNodeColors(null));
                reset();
            }
        });
        optionsMenu.add(jmi);
        jmi = new JMenuItem("Delete All Assignments And Reset List...", IconFactory.menuIcon(IconFactory.GLYPH.RECYCLE));
        jmi.addActionListener(e -> {
            if (sntui.guiUtils.getConfirmation("Delete all delineations and reset list?", "Full Reset?")) {
                getFallbackColorPaths().forEach(p -> p.setNodeColors(null));
                resetGUI();
            }
        });
        optionsMenu.add(jmi);
        optionsButton.addMouseListener(new MouseAdapter() {

            @Override
            public void mousePressed(final MouseEvent e) {
                optionsMenu.show(optionsButton, optionsButton.getWidth() / 2, optionsButton.getHeight() / 2);
            }
        });
        return optionsButton;
    }

    private void rebuildAssigments() {
        if (labelRAI != null) {
            // Label-image source: re-import from stored image
            final RandomAccessibleInterval<? extends RealType<?>> rai = labelRAI;
            final double[] sp = labelSpacing;
            reset();
            importFromLabelImage(rai, sp);
        } else {
            delineations.forEach(d -> {
                if (d.roi != null && d.roi != Delineation.DUMMY_ROI) {
                    // ROI source: re-assign from ROI
                    d.assignRoi(d.roi, pafm.getPathsInROI(d.roi));
                } else if (d.roi == Delineation.DUMMY_ROI) {
                    // Atlas source: re-color from existing node values
                    d.colorPathNodesByLabel(pafm.getPaths());
                }
                d.updateWidget();
            });
        }
        if (sntui != null) sntui.plugin.updateAllViewers();
    }

    private ImagePlus getLabelImage() {
        final ImagePlus[] candidates = ImpUtils.getNonSNTOpenImages();
        ImagePlus labelImp = null;
        if (candidates.length > 0) {
            final String[] titles = Arrays.stream(candidates).map(ImagePlus::getTitle).toArray(String[]::new);
            final String choice = sntui.guiUtils.getChoice("Select the labels/masks image:",
                    "Import from Labels Image", titles, titles[0]);
            if (choice == null) return null;
            labelImp = Arrays.stream(candidates).filter(imp -> choice.equals(imp.getTitle()))
                    .findFirst().orElse(null);
        } else {
            final java.io.File f = sntui.openFile("tif");
            if (f != null) labelImp = ImpUtils.open(f);
        }
        if (labelImp == null) return null;
        if (labelImp.getNChannels() > 1 || labelImp.getNFrames() > 1) {
            sntui.guiUtils.error("The selected image is a hyperstack (" + labelImp.getNChannels()
                    + " channel(s), " + labelImp.getNFrames() + " frame(s)). Please select a single-channel,"
                    + " single-timepoint labels image.");
            return null;
        }
        return labelImp;
    }

    private void mergeDelineations(final Delineation receiver, final List<Delineation> toBeMergedAndDeleted) {
        final Set<Long> labelsToMerge = toBeMergedAndDeleted.stream().map(d -> d.label).collect(Collectors.toSet());
        final Roi templateInitialRoi = receiver.roi;
        toBeMergedAndDeleted.forEach(d -> {
            if (receiver.roi != null && receiver.roi != Delineation.DUMMY_ROI && d.roi != null) {
                receiver.roi = new ShapeRoi(d.roi).or(new ShapeRoi(receiver.roi));
            }
            delineations.remove(d);
            delineations.add(new Delineation(d.label, d.color));
        });
        if (templateInitialRoi != null && !templateInitialRoi.equals(receiver.roi)) {
            receiver.assignRoi(receiver.roi, pafm.getPathsInROI(receiver.roi));
        } else {
            pafm.getPaths().forEach(p -> {
                for (int n = 0; n < p.size(); n++) {
                    if (labelsToMerge.contains(-(long)p.getNodeValue(n))) {
                        p.setNodeValue(-receiver.label, n);
                        p.setNodeColor(receiver.color, n);
                    }
                }
            });
        }
        delineationsPanel.removeAll();
        delineations.forEach(d-> delineationsPanel.add(d.getWidget()));
        delineationsPanel.validate();
        delineationsPanel.repaint();
        sntui.plugin.updateAllViewers();
    }

    private List<Path> getFallbackColorPaths() {
        return pafm.getPaths().stream().filter(p -> {
            for (int i = 0; i < p.size(); i++) if (fallbackColor.equals(p.getNodeColor(i))) return true;
            return false;
        }).toList();
    }

    private boolean resetAuthorizedByUser() {
        final boolean needed = delineations.stream().anyMatch(d -> d.roi != null);
        if (!needed) return true;
        if (sntui.guiUtils.getConfirmation("Existing assignments will be cleared. Proceed?",
                "Remove All Assignments?")) {
            reset();
            return true;
        }
        return false;
    }

    private void resetGUI() {
        delineations.clear();
        delineationsPanel.removeAll();
        initializeDefaultPanel(10);
        reset();
        delineationsPanel.validate();
        delineationsPanel.repaint();
    }

    /**
     * Deletes all delineations.
     */
    public void reset() {
        removeDelineationColorsFromAllPaths(true);
        delineations.forEach(d -> {
            d.roi = null;
            d.updateWidget();
        });
        labelRAI = null;
        labelSpacing = null;
        delineationToImageLabel = null;
    }

    public List<Roi> getDelineationROIs() {
        return getValidDelineationROIs();
    }

    /**
     * Loads delineations from a list of area ROIs. Each ROI is mapped to a
     * delineation entry, and path nodes whose XY coordinates fall within the
     * ROI are assigned to the corresponding delineation. If an ROI has been
     * renamed or colored (stroke or fill), those properties are transferred
     * to the delineation.
     *
     * @param delineationROIs the area ROIs to import; {@code null} or empty
     *                        lists return 0
     * @return the number of ROIs successfully associated with at least one path
     */
    public int load(final List<Roi> delineationROIs) {
        if (delineationROIs == null || delineationROIs.isEmpty())
            return 0;
        expandCapacityTo(delineationROIs.size());
        int outCounter = 0;
        for (int i = 0; i < delineationROIs.size(); i++) {
            final Roi roi = delineationROIs.get(i);
            final Collection<Path> paths = pafm.getPathsInROI(roi);
            if (paths.isEmpty()) outCounter++;
            final Delineation delineation = delineations.get(i);
            delineation.assignRoi(roi, paths);
            // if user assigned a label to the ROI being imported, use it
            if (roi.getName() != null && !roi.getName().isEmpty()) {
                delineation.rename(roi.getName());
            }
            // if user assigned a color to the ROI being imported, use it
            Color roiColor = roi.getStrokeColor();
            if (roiColor == null) roiColor = roi.getFillColor();
            if (roiColor != null) {
                delineation.color = roiColor;
                delineation.colorChanged(true, false);
            }
        }
        delineations.forEach(Delineation::updateWidget);
        sntui.plugin.updateAllViewers();
        return delineationROIs.size() - outCounter;
    }

    /**
     * Imports delineations from a labels image. Each unique non-zero integer
     * value becomes a delineation. Path nodes are assigned based on the label
     * value at their pixel coordinates. The label image is stored internally
     * for on-the-fly distance computation in {@link #measure()}.
     *
     * @param labelImg the labels image (XYZ or XY); 0 = background
     * @return the number of unique labels imported
     */
    public int importFromLabelImage(final RandomAccessibleInterval<? extends RealType<?>> labelImg) {
        return importFromLabelImage(labelImg, null);
    }

    /**
     * Imports delineations from a labels image with explicit pixel spacing.
     *
     * @param labelImg the labels image (XYZ or XY); 0 = background
     * @param spacing  pixel spacing [x, y] or [x, y, z]; if {@code null},
     *                 spacing is inferred from axes metadata (if
     *                 {@link ImgPlus}) or defaults to [1, 1, 1]
     * @return the number of unique labels imported
     */
    public int importFromLabelImage(final RandomAccessibleInterval<? extends RealType<?>> labelImg,
                                     final double[] spacing) {
        if (labelImg == null) return 0;

        // Validate that the image is a plausible labels/masks image
        if (!ImgUtils.isLabelImage(labelImg, MAX_LABEL_IMAGE_CLASSES)) {
            SNTUtils.log("Image does not appear to be a valid labels/masks "
                    + "image. Expected: non-negative integer values, 0 = background, "
                    + "at most " + MAX_LABEL_IMAGE_CLASSES + " unique classes.");
            return -1;
        }

        // Collect unique non-zero labels
        final Set<Integer> uniqueLabels = new TreeSet<>();
        final Cursor<? extends RealType<?>> cursor = labelImg.cursor();
        while (cursor.hasNext()) {
            final int val = (int) cursor.next().getRealDouble();
            if (val != 0) uniqueLabels.add(val);
        }
        if (uniqueLabels.isEmpty()) return 0;

        this.labelRAI = labelImg;
        this.labelSpacing = ImgUtils.resolveSpacing(labelImg, spacing);
        this.delineationToImageLabel = new LinkedHashMap<>();

        // Create delineations for each label
        expandCapacityTo(uniqueLabels.size());
        final Map<Integer, Delineation> imgLabelToDelineation = new LinkedHashMap<>();
        int idx = 0;
        for (final int labelVal : uniqueLabels) {
            final Delineation d = delineations.get(idx++);
            d.roi = Delineation.DUMMY_ROI;
            d.rename("Label " + labelVal);
            imgLabelToDelineation.put(labelVal, d);
            delineationToImageLabel.put(d.label, labelVal);
        }

        // Assign path nodes based on label at their pixel coordinates
        final int nDims = labelImg.numDimensions();
        final RandomAccess<? extends RealType<?>> ra = labelImg.randomAccess();
        int outOfBoundsCount = 0;
        for (final Path p : pafm.getPaths()) {
            for (int i = 0; i < p.size(); i++) {
                final long px = p.getXUnscaled(i);
                final long py = p.getYUnscaled(i);
                final long pz = (nDims > 2) ? p.getZUnscaled(i) : 0;
                // Skip nodes outside the labels image bounds
                if (px < labelImg.min(0) || px > labelImg.max(0)
                        || py < labelImg.min(1) || py > labelImg.max(1)
                        || (nDims > 2 && (pz < labelImg.min(2) || pz > labelImg.max(2)))) {
                    p.setNodeColor(fallbackColor, i);
                    outOfBoundsCount++;
                    continue;
                }
                if (nDims > 2) {
                    ra.setPosition(new long[]{px, py, pz});
                } else {
                    ra.setPosition(new long[]{px, py});
                }
                final int labelVal = (int) ra.get().getRealDouble();
                final Delineation d = imgLabelToDelineation.get(labelVal);
                if (d != null) {
                    p.setNodeValue(-d.label, i);
                    p.setNodeColor(d.color, i);
                } else {
                    p.setNodeColor(fallbackColor, i);
                }
            }
        }
        if (outOfBoundsCount > 0) {
            SNTUtils.log("Labels import: " + outOfBoundsCount
                    + " node(s) were outside the labels image bounds and left unassigned.");
        }

        delineations.forEach(Delineation::updateWidget);
        sntui.plugin.updateAllViewers();
        return uniqueLabels.size();
    }

    /**
     * Convenience overload accepting an {@link ImagePlus}, which is converted
     * to an {@link ImgPlus} via {@link ImpUtils#toImgPlus3D(ImagePlus, int, int)}.
     *
     * @param labelImp the labels ImagePlus
     * @return the number of unique labels imported
     */
    public int importFromLabelImage(final ImagePlus labelImp) {
        if (labelImp == null) return 0;
        final ImgPlus<?> imgPlus = ImpUtils.toImgPlus3D(labelImp, 1, 1);
        @SuppressWarnings("unchecked")
        final RandomAccessibleInterval<? extends RealType<?>> rai =
                (RandomAccessibleInterval<? extends RealType<?>>) imgPlus;
        return importFromLabelImage(rai);
    }

    private void toRoiManager(final List<Roi> rois) {
        if (noAssignmentsExistError()) return;
        if (!rois.isEmpty()) {
            RoiManager rm = RoiManager.getInstance2();
            if (rm == null) rm = new RoiManager();
            for (final Roi roi : rois) rm.addRoi(roi);
        }
    }

    private void removeDelineationColorsFromAllPaths(final boolean removeLabelsToo) {
        for (final Path p : pafm.getPaths()) {
            if (pathHasDelineationLabels(p)) {
                p.setNodeColors(null);
                if (removeLabelsToo) p.setNodeValues(null);
            }
        }
        sntui.plugin.updateAllViewers();
    }

    /**
     * Checks if the given trees have any delineation labels.
     *
     * @param trees the collection of trees to be inspected
     * @return true if any of the trees has delineation labels, false otherwise
     */
    public static boolean hasDelineationLabels(final Collection<Tree> trees) {
        return trees.stream().anyMatch(DelineationsManager::hasDelineationLabels);
    }

    /**
     * Checks if the given tree has any delineation labels.
     *
     * @param tree the collection of paths to be inspected
     * @return true if the tree has delineation labels, false otherwise
     */
    public static boolean hasDelineationLabels(final Tree tree) {
        return tree.list().stream().anyMatch(DelineationsManager::pathHasDelineationLabels);
    }

    private static boolean pathHasDelineationLabels(final Path p) {
        if (!p.hasNodeValues()) return false;
        for (int i = 0; i < p.size(); i++) {
            if (p.getNodeValue(i) < 0) return true;
        }
        return false;
    }

    private boolean noAssignmentsExistError() {
        final List<Path> paths = pafm.getPaths();
        final boolean noROIs = delineations.stream().noneMatch(d -> d.roi != null);
        final boolean noLabels = paths.stream().noneMatch(DelineationsManager::pathHasDelineationLabels);
        if (noLabels && noROIs) {
            sntui.guiUtils.error("No assignments exist.");
            return true;
        }
        return false;
    }

    private void nonDelineationMappingWarning() {
        final boolean nonDelineationMap = pafm.getPaths().stream().anyMatch( p -> {
            if (p.hasNodeValues()) {
                for (int i = 0; i < p.size(); i++) {
                    if (p.getNodeValue(i) > 0) return true;
                }
            }
            return false;
        });
        if (nonDelineationMap) {
            sntui.showMessage("Some paths have numeric annotations or non-delineation mappings. It may be " +
                    "necessary to remove them or run <i>Rebuild Assignments</i> to ensure that delineations " +
                    "are parsed accurately.", "Warning: Mixed Mappings Detected");
        }
    }

    private List<int[]> findGroupIndices(final Path p) {
        final List<int[]> result = new ArrayList<>();
        if (p.size() == 0 || !p.hasNodeValues()) {
            return result;
        }
        int start = 0;
        for (int i = 0; i < p.size(); i++) {
            final double nv1 = p.getNodeValue(start);
            final double nv2 = p.getNodeValue(i);
            if (!(nv1 < 0 || nv2 < 0)) continue;
            if (nv1 != nv2) {
                result.add(new int[]{start, i - 1});
                start = i;
            }
        }
        result.add(new int[]{start, p.size() - 1});
        return result;
    }

    private void delineateFromPrompt() {
        if (sntui.noPathsError()) return;
        final Collection<Tree> trees = sntui.getPathManager().getMultipleTrees();
        if (trees == null || trees.isEmpty()) {
            return;
        }
        final Set<BrainAnnotation> uniqueAnnotations = new TreeSet<>(Comparator.comparing(BrainAnnotation::toString));
        trees.forEach(tree -> uniqueAnnotations.addAll(new TreeStatistics(tree).getAnnotations()));
        if (uniqueAnnotations.isEmpty()) {
            sntui.guiUtils.error("None of the reconstructions contain annotations.");
            return;
        }
        final String[] uniqueAnnotationsArray = uniqueAnnotations.stream().map(BrainAnnotation::toString).toArray(String[]::new);
        final List<String> choices = sntui.guiUtils.getMultipleChoices("Select Annotations to Delineate",
                uniqueAnnotationsArray, uniqueAnnotationsArray[0]);
        if (choices == null || choices.isEmpty() || !resetAuthorizedByUser()) return;
        final Set<BrainAnnotation> chosenAnnotations = uniqueAnnotations.stream().filter(a -> choices.contains(a.toString())).collect(Collectors.toSet());
        delineate(trees, chosenAnnotations);
    }

    void delineate(final Collection<Tree> trees, final Set<BrainAnnotation> annotations) {
        final int n = annotations.size();
        expandCapacityTo(n);
        final Map<Delineation, BrainAnnotation> map = new HashMap<>(n);
        final Iterator<BrainAnnotation> it = annotations.iterator();
        for (int i = 0; i < n; i++) {
            final Delineation delineation = delineations.get(i);
            delineation.roi = Delineation.DUMMY_ROI;
            final BrainAnnotation annotation = it.next();
            delineation.rename(annotation.acronym() + " [ID: " + annotation.id() + "]");
            map.put(delineation, annotation);
        }
        trees.forEach(tree -> map.forEach((delineation, annotation) -> tree.list().forEach(path -> {
            for (int i = 0; i < path.size(); i++) {
                if (annotation.equals(path.getNodeAnnotation(i))) {
                    path.setNodeValue(-delineation.label, i);
                    path.setNodeColor(delineation.color, i);
                } else {
                    final Delineation d = getDelineation((long) path.getNodeValue(i));
                    path.setNodeColor((d == null) ? fallbackColor : d.color, i);
                }
            }
        })));
        for (int i = 0; i < n; i++) delineations.get(i).updateWidget();
        sntui.plugin.updateAllViewers();
    }

    /**
     * Computes the calibrated Euclidean distance transform for a single label
     * in the stored label image. Each pixel in the result holds the calibrated
     * distance to the nearest voxel of the given label.
     *
     * @param labelVal the label-image value to compute distances to
     * @return calibrated EDT image, or {@code null} if no label image is stored
     */
    private Img<FloatType> computeEDTForLabel(final int labelVal) {
        return DetectorUtils.computeEDT(labelRAI, labelVal, labelSpacing);
    }

    /**
     * Samples the distance-to-label at each node in the given paths using a
     * precomputed calibrated EDT.
     *
     * @param paths the path sections to measure
     * @param edt   calibrated EDT image
     * @return array of calibrated distances (one per node across all paths)
     */
    private double[] sampleDistancesForPaths(final List<Path> paths,
                                              final Img<FloatType> edt) {
        return DetectorUtils.sampleDistances(paths, edt);
    }

    private class Delineation {
        static final int UNDEFINED_LABEL = 9999;
        static final Roi DUMMY_ROI = new Roi(0,0,0,0); // delineations that are not based in ROIs
        Color color;
        Roi roi;
        String name;
        final long label;
        final JTextFieldLabel field;
        final AbstractButton colorButton;
        final AbstractButton clearButton;
        final AbstractButton revealButton;
        final AbstractButton assignButton;

        Delineation(final long label, final Color color) {
            if (label < 1 || label == UNDEFINED_LABEL) {
                // labels are applied as negative numbers, so we'll impose positive labels
                throw new IllegalArgumentException("Label must be greater than 0 and not " + UNDEFINED_LABEL);
            }
            if (delineations.stream().anyMatch(d -> d.label == label)) {
                throw new IllegalArgumentException("Duplicate delineation label: " + label);
            }
            this.color = color;
            this.label = label;
            name = "Delineation " + label;
            assignButton = assignFromRoiButton();
            clearButton = clearButton();
            colorButton = colorButton();
            revealButton = revealButton();
            field = new JTextFieldLabel(this);
        }

        void untagNodes(final Collection<Path> paths) {
            for (final Path p : paths) {
                for (int i = 0; i < p.size(); i++) {
                    if (p.getNodeValue(i) == -label) {
                        p.setNodeValue(-UNDEFINED_LABEL, i);
                        p.setNodeColor(fallbackColor, i);
                    }
                }
            }
        }

        void assignRoi(final Roi roi, final Collection<Path> paths) {
            if (DUMMY_ROI == roi) {
                this.roi = DUMMY_ROI;
            } else {
                this.roi = (Roi) roi.clone();
                this.roi.setName(name);
                this.roi.setStrokeColor(color);
                colorPathNodesByLabel(paths);
            }
        }

        void colorPathNodesByLabel(final Collection<Path> paths) {
            for (final Path p : paths) {
                for (int i = 0; i < p.size(); i++) {
                    if (roi.contains(p.getXUnscaled(i), p.getYUnscaled(i))) {
                        p.setNodeValue(-label, i);
                        p.setNodeColor(color, i);
                    } else {
                        final Delineation d = getDelineation((long) p.getNodeValue(i));
                        p.setNodeColor((d == null) ? fallbackColor : d.color, i);
                    }
                }
            }
        }

        void rename(final String newName) {
            name = newName;
            field.setText(name);
            if (roi != null && roi != DUMMY_ROI) roi.setName(name);
        }

        JToolBar getWidget() {
            final JToolBar toolbar = new JToolBar();
            toolbar.add(clearButton);
            toolbar.add(Box.createHorizontalStrut(5));
            toolbar.add(revealButton);
            toolbar.add(Box.createHorizontalStrut(5));
            toolbar.add(colorButton);
            toolbar.add(Box.createHorizontalStrut(5));
            toolbar.add(field.editButton);
            toolbar.add(field);
            toolbar.addSeparator();
            toolbar.add(assignButton);
            updateWidget();
            return toolbar;
        }

        private JButton assignFromRoiButton() {
            final JButton b = new JButton("Assign");
            if (sntui.plugin.isStreamMode()) b.setToolTipText(SNTUI.InternalUtils.getCropOnlyTooltip());
            b.addActionListener(e -> {
                if (noAssignmentPossible(this) || noImagePlusAvailableError()) return;
                final Roi roi = sntui.plugin.getImagePlus().getRoi();
                if (roi == null) {
                    sntui.guiUtils.error("No ROI is currently active. Please create an area ROI first.");
                    return;
                }
                if (!roi.isArea()) {
                    sntui.guiUtils.error("The active ROI is not an area ROI. Delineations require "
                            + "closed regions (polygons, ovals, freehand/traced areas, etc.).");
                    return;
                }
                final Delineation existingDelineation = getDelineation(roi);
                if (this.equals(existingDelineation)) {
                    sntui.guiUtils.error("ROI is already defining this delineation.");
                } else if (existingDelineation != null) {
                    sntui.guiUtils.error("ROI is already assigned to " + existingDelineation.name + ".");
                } else {
                    final Collection<Path> paths = pafm.getPathsInROI(roi);
                    if (paths.isEmpty() && !sntui.guiUtils.getConfirmation("No paths are associated with ROI. Assign it anyway?",
                            "No Paths in ROI")) {
                        return;
                    }
                    if (this.roi != null) {
                        // Clear stale labels from the OLD roi's paths, not the new one
                        untagNodes((this.roi == DUMMY_ROI) ? pafm.getPaths() : pafm.getPathsInROI(this.roi));
                    }
                    assignRoi(roi, paths);
                    sntui.plugin.updateAllViewers();
                }
                updateWidget();
            });
            return b;
        }

        private JButton clearButton() {
            final JButton b = GuiUtils.Buttons.delete(IconFactory.selectedColor());
            b.setToolTipText("Deletes current assignment");
            b.addActionListener(e -> {
                if (roi == null) return;
                untagNodes((roi == DUMMY_ROI) ? pafm.getPaths() : pafm.getPathsInROI(roi));
                roi = null;
                sntui.plugin.updateAllViewers();
                updateWidget();
            });
            return b;
        }

        private JButton revealButton() {
            final JButton button = GuiUtils.Buttons.show(IconFactory.selectedColor());
            button.setEnabled(roi != null);
            button.setToolTipText("Show/Hide assigned ROI");
            button.addActionListener(e -> {
                if (roi == null || roi == DUMMY_ROI) {
                    sntui.guiUtils.error("No ROI assignment has occurred.");
                    return;
                }
                if (noImagePlusAvailableError()) return;
                final ImagePlus imp = sntui.plugin.getImagePlus();
                final Roi roi = imp.getRoi();
                if (this.roi.equals(roi) && roi.isVisible()) {
                    imp.resetRoi(); // hide it
                } else {
                    imp.saveRoi();
                    imp.setRoi(this.roi); // show it
                }
            });
            return button;
        }

        private void colorChanged(final boolean updateIcon, final boolean notifyViewers) {
            if (updateIcon)
                colorButton.setIcon(IconFactory.accentIcon(color, true));
            if (roi == DUMMY_ROI) {
                colorPathNodesByLabel(pafm.getPaths());
            } else if (roi != null) {
                colorPathNodesByLabel(pafm.getPathsInROI(roi));
            }
            if (notifyViewers) sntui.plugin.updateAllViewers();
        }

        private JButton colorButton() {
            final JButton b = new JButton(IconFactory.accentIcon(color, true));
            b.setToolTipText("Delineation color");
            b.addActionListener(e -> {
                final Color newColor = sntui.guiUtils.getColor("Color for " + name, color, (String[]) null);
                if (newColor == null || newColor.equals(color)) return;
                color = newColor;
                colorChanged(true, true);
            });
            return b;
        }

        private void updateWidget() {
            clearButton.setEnabled(roi != null);
            revealButton.setEnabled(roi != null && roi != DUMMY_ROI);
            final Color color = (roi == null) ? IconFactory.secondaryColor() : IconFactory.selectedColor();
            assignButton.setIcon(IconFactory.buttonIcon('\uf359', true, color));
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;
            return label == ((Delineation) o).label;
        }

        @Override
        public int hashCode() {
            return Long.hashCode(label);
        }
    }


    private OntologyBrowser getOrCreateOntologyBrowser() {
        if (ontologyBrowser == null) {
            ontologyBrowser = new OntologyBrowser(true);
            ontologyBrowser.addAllenCCFOntology();
            ontologyBrowser.addDrosophilaOntology();
            ontologyBrowser.setPathFormatter(OntologyBrowser.ACRONYM_ONLY_FORMATTER);
            ontologyBrowser.setPreferredSize(new Dimension(350, 500));
        }
        return ontologyBrowser;
    }

    private class JTextFieldLabel extends FlatTextField {

        final Delineation delineation;
        final JToggleButton editButton;
        final JButton browseButton;

        JTextFieldLabel(final Delineation delineation) {
            super();
            setText(delineation.name);
            this.delineation = delineation;
            setBorder(null);
            setPlaceholderText(defaultLabel());
            setShowClearButton(true);

            // Leading component: ontology browse button
            browseButton = new JButton(IconFactory.buttonIcon(IconFactory.GLYPH.SEARCH, getDisabledTextColor(), .75f));
            browseButton.setToolTipText("Name from ontology...");
            browseButton.addActionListener(e -> {
                final OntologyBrowser browser = getOrCreateOntologyBrowser();
                browser.clearSelection();
                final List<String> paths = browser.showDialog(sntui, "Select Term for '" + delineation.name + "'");
                if (paths != null && !paths.isEmpty()) {
                    delineation.rename(paths.getFirst());
                }
            });
            setLeadingComponent(browseButton);
            setEditable(false);
            editButton = GuiUtils.Buttons.edit();
            editButton.setSelected(false);
            editButton.setToolTipText("Rename Delineation " + delineation.label);
            editButton.addItemListener(e -> {
                if (editButton.isSelected()) {
                    setEditable(true);
                } else {
                    setEditable(false);
                    acceptInput();
                }
            });
            addActionListener(e -> editButton.setSelected(false)); // triggered by Enter key
        }

        private void acceptInput() {
            delineation.rename((validInput()) ? getText() : defaultLabel());
        }

        private String defaultLabel() {
            return "Delineation " + delineation.label;
        }

        private boolean validInput() {
            final String text = getText();
            return text != null && !text.isEmpty() && delineations.stream().noneMatch(d -> d != delineation && d.name.equals(text));
        }

        @Override
        public void setEditable(boolean editable) {
            super.setEditable(editable);
            super.setFocusable(editable);
            if (editable) requestFocusInWindow();
            if (browseButton != null) browseButton.setVisible(editable);
        }
    }
}
