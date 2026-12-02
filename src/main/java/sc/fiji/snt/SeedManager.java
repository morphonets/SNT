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

import com.formdev.flatlaf.ui.FlatRoundBorder;
import ij.ImagePlus;
import ij.gui.Roi;
import ij.plugin.frame.RoiManager;
import net.imglib2.display.ColorTable;
import net.imglib2.realtransform.AffineTransform3D;
import org.scijava.command.CommandService;
import sc.fiji.snt.analysis.NodeStatistics;
import sc.fiji.snt.analysis.curation.PlausibilityCheck;
import sc.fiji.snt.gui.CalloutManager;
import sc.fiji.snt.gui.FileDrop;
import sc.fiji.snt.gui.GuiUtils;
import sc.fiji.snt.gui.IconActionableMenuItem;
import sc.fiji.snt.gui.IconFactory;
import sc.fiji.snt.gui.IconFactory.GLYPH;
import sc.fiji.snt.gui.SNTCommandFinder;
import sc.fiji.snt.gui.cmds.*;
import sc.fiji.snt.plugin.DetectTuftsCmd;
import sc.fiji.snt.plugin.RootDetectorCmd;
import sc.fiji.snt.plugin.SomaDetectorCmd;
import sc.fiji.snt.seed.*;
import smile.neighbor.KDTree;
import smile.neighbor.Neighbor;
import sc.fiji.snt.util.ImpUtils;
import sc.fiji.snt.util.PointInCanvas;
import sc.fiji.snt.util.PointInImage;
import sc.fiji.snt.viewer.AbstractBigViewer;

import javax.swing.*;
import javax.swing.event.ChangeListener;
import javax.swing.table.TableRowSorter;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.List;

/**
 * Reusable JPanel that controls a {@link SeedOverlay}: visibility, LUT,
 * confidence range, transparency, counters, CSV import/export/clear, plus
 * an inline JTable for browsing and editing individual seeds. Used as the
 * content of SNTUI's "Seeds" tab. Multiple instances can coexist on the
 * same {@link SeedOverlay}; each registers its own listener and synchronizes
 * via the overlay (the data model is the source of truth).
 * <p>
 * Caller must invoke {@link #dispose()} when the panel is removed from its
 * parent so the overlay and table-model listeners are unregistered.
 *
 * @author Tiago Ferreira
 * @see SeedOverlay
 */
public class SeedManager extends JPanel {

    private static final long serialVersionUID = 1L;

    private final SNT snt;
    private final SNTUI sntui;
    private final SeedOverlay overlay;
    private final SeedOverlay.SeedOverlayListener overlayListener;
    private final Action toggleVisibilityAction;
    private JLabel countLabel;
    private LutRamp lutRamp;
    private JComboBox<SeedOverlay.ColorMode> colorModeCombo;
    private JSlider lowerSlider;
    private JSlider upperSlider;
    private JSpinner lowerSpinner;
    private JSpinner upperSpinner;
    private JTable seedTable;
    private SeedTableModel tableModel;
    private TableRowSorter<SeedTableModel> tableSorter;
    private JScrollPane tableScroll;
    private GridBagConstraints tableScrollGbc;
    private GuiUtils.Tables.DetachableTable tableDetacher;
    /**
     * Zoom level applied when navigating to a seed by double-clicking a table
     * row. Initialised to roughly two zoom steps above the current canvas
     * magnification (see {@link GuiUtils.VisitingZoom#resetFor}).
     */
    private final GuiUtils.VisitingZoom visitingZoom = new GuiUtils.VisitingZoom();
    /**
     * Zoom controls (bottom toolbar): meaningless without a live {@link ImagePlus} (Stream mode's flyToSeed() only
     * repositions the Bdv/Bvv camera, so these are disabled whenever {@code snt.getImagePlus()} is {@code null}.
     * Kept in sync with Stream mode's materialized-crop state via {@code SNTUI#updateMaterializationDependentControls()}
     * (see {@link #updateZoomControlsEnabled()}).
     */
    private JLabel zoomLabel;
    private JSpinner zoomSpinner;
    private JButton resetZoomButton;

    /**
     * Guards against feedback loops between widget listeners and overlay fires.
     */
    private boolean updatingFromOverlay;

    /**
     * Creates a panel bound to the given SNT instance's {@link SeedOverlay}.
     * Registers an overlay listener immediately; call {@link #dispose()} to
     * unregister.
     */
    public SeedManager(final SNTUI sntui) {
        super();
        this.sntui = sntui;
        this.snt = sntui.plugin;
        this.overlay = snt.getSeedOverlay();
        this.overlayListener = source -> SwingUtilities.invokeLater(this::refreshFromOverlay);
        toggleVisibilityAction = toggleVisibilityAction();
        visitingZoom.resetFor(snt.getImagePlus());
        buildLayout();
        overlay.addListener(overlayListener);
        refreshFromOverlay();
        // Apply default column widths once the layout has been realized
        SwingUtilities.invokeLater(this::resizeColumns);
    }

    /**
     * Unregisters the overlay listener and the table-model listener, and
     * closes the detached-table dialog if it's open. Idempotent.
     * <p>
     * Must be called when this panel is removed from its parent:
     * {@code overlay.addListener(overlayListener)} pins this panel to the
     * overlay's lifetime, so skipping {@code dispose()} leaks the panel
     * and its table model until SNT shuts down.
     */
    public void dispose() {
        overlay.removeListener(overlayListener);
        if (tableModel != null) tableModel.dispose();
        if (tableDetacher != null && tableDetacher.isDetached()) {
            tableDetacher.dock();
        }
    }

    private void buildLayout() {
        setLayout(new GridBagLayout());
        // We want each top-level row to span the full panel width
        final GridBagConstraints gbc = GuiUtils.defaultGbc();
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1;
        gbc.gridx = 0;
        gbc.gridy = 0;

        // Seeds section: heading + short synopsis
        SNTUI.InternalUtils.addSeparatorWithURL(this, "Seeds:",
                "https://imagej.net/plugins/snt/seeds", true, gbc, false);
        gbc.gridy++;
        add(GuiUtils.longSmallMsg(panelHeading(), this), gbc);
        gbc.gridy++;

        // Display section
        GuiUtils.addSeparator(this, "Display:", true, gbc);
        gbc.gridy++;
        add(buildDisplayRow(), gbc);
        gbc.gridy++;
        GuiUtils.addSeparator(this, "Confidence Filtering:", true, gbc);
        gbc.gridy++;

        add(buildSliderRow("Lower:", true), gbc);
        gbc.gridy++;
        add(buildSliderRow("Upper:", false), gbc);
        gbc.gridy++;
        // Wrap countLabel in a toolbar-styled panel so its left/right margins line up with the slider rows above
        // (and the display toolbar above  those). Adding the bare JLabel here would float against the panel's raw insets
        countLabel = new JLabel();
        final JPanel countRow = toolbarStyledRow();
        countRow.add(countLabel);
        add(countRow, gbc);
        gbc.gridy++;

        // Seeds (table) section
        gbc.fill = GridBagConstraints.BOTH;
        gbc.weighty = 1;
        tableScroll = buildTablePane();
        // Capture the constraints used here so redockTableScroll() can restore
        // the pane to the same grid cell after a detach (RELATIVE would not
        // work because the bottom toolbar sits below this row).
        tableScrollGbc = (GridBagConstraints) gbc.clone();
        add(tableScroll, tableScrollGbc);
        gbc.gridy++;

        // Action toolbar
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weighty = 0;
        add(bottomToolbar(), gbc);
    }

    private String panelHeading() {
        return """
                Seeds are candidate 3D points (e.g. deep-learning detections, ROI centroids, segmentation masks, \
                used as anchors by autotracers and other commands. Filter by confidence, color by attribute \
                (confidence, index, source, or type), and inspect/edit/delete seeds in the table below.
                
                Double-click a row to navigate to its location; Alt+click on the canvas (while tracing is paused) \
                to edit the nearest seed.""";
    }

    private JToolBar buildDisplayRow() {

        final JToggleButton visibilityToggle = GuiUtils.Buttons.toolbarToggleButton(
                toggleVisibilityAction,
                "Show/hide seeds",
                IconFactory.GLYPH.EYE, IconFactory.GLYPH.EYE_SLASH);
        visibilityToggle.setSelected(overlay.isVisible() && !overlay.isEmpty());

        colorModeCombo = buildColorModeCombo();
        lutRamp = new LutRamp(overlay::getColorTable, overlay::getLowConfidence, overlay::getHighConfidence);
        final JToolBar p = new JToolBar();
        p.setFloatable(false);
        p.add(visibilityToggle);
        p.add(Box.createHorizontalGlue());
        p.add(lutRamp);
        p.add(colorModeCombo);
        p.add(Box.createHorizontalGlue());
        p.add(GuiUtils.Buttons.ColorTableButton(1f, overlay::setColorTable, SeedOverlay.DEFAULT_COLOR_TABLE_NAME,
                getUnknownConfidenceColorMenuItem(), getTransparencyMenuItem(), new JMenuItem("separator"),
                getRescaleConfidenceMenuItem()));
        return p;
    }

    private JMenuItem getUnknownConfidenceColorMenuItem() {
        final IconActionableMenuItem jmi = new IconActionableMenuItem("Fallback Color...",
                IconFactory.nodeIcon(overlay.getUnknownConfidenceColor()));
        jmi.setToolTipText("<HTML>Fallback color for seeds with undetermined (<i>NaN</i>) confidence,<br>" +
                "e.g. a detector batch too small or too uniform to normalize against.<br>" +
                "Only used in Confidence color mode.<br>Click icon to reset.");
        jmi.addActionListener(e -> {
            final Color newColor = sntui.guiUtils.getColor("Unknown Confidence Color",
                    overlay.getUnknownConfidenceColor(), (String[]) null);
            if (newColor == null || newColor.equals(overlay.getUnknownConfidenceColor())) return;
            overlay.setUnknownConfidenceColor(newColor);
            jmi.setIcon(IconFactory.nodeIcon(newColor));
        });
        jmi.setIconHoverIcon(IconFactory.menuIcon(IconFactory.GLYPH.UNDO));
        jmi.addIconActionListener(e -> {
            overlay.setUnknownConfidenceColor(null); // resets to default; see SeedOverlay#setUnknownConfidenceColor
            jmi.setIcon(IconFactory.nodeIcon(overlay.getUnknownConfidenceColor()));
            sntui.showStatus("Seed fallback color reset", true);
            GuiUtils.MenuItems.reshowPopup(jmi);
        });
        return jmi;
    }

    private JMenuItem getTransparencyMenuItem() {
        // overlay.getTransparency() is an OPACITY multiplier (1.0 = fully opaque)
        return GuiUtils.MenuItems.transparencyItem("seed markers", () -> sntui.guiUtils,
                overlay::getTransparency, overlay::setTransparency, s -> sntui.showStatus(s, true));
    }

    private JMenuItem getRescaleConfidenceMenuItem() {
        final JMenuItem menuItem = new JMenuItem("Fit Confidence Range to Data",
                IconFactory.menuIcon(IconFactory.GLYPH.ARROWS_DLUR));
        menuItem.setToolTipText("<HTML>Sets the Lower/Upper confidence sliders to the current<br>" +
                "minimum/maximum confidence across all seeds, so the CONFIDENCE<br>" +
                "color-coding spans the full data range again. Run this after<br>" +
                "editing a seed's confidence, or after loading/detecting new seeds");
        menuItem.addActionListener(e -> {
            if (noSeedsError()) return;
            if (overlay.size() < 2) {
                sntui.error("There must be at least 2 seeds.");
                return;
            }
            double min = Double.POSITIVE_INFINITY;
            double max = Double.NEGATIVE_INFINITY;
            for (final SeedPoint s : overlay.list()) {
                if (s.confidence < min) min = s.confidence;
                if (s.confidence > max) max = s.confidence;
            }
            overlay.setConfidenceRange(min, max);
        });
        return menuItem;
    }

    /**
     * Compact dropdown that switches between {@link SeedOverlay.ColorMode}
     * values. The custom renderer prettifies the enum names so the user
     * sees {@code Confidence / Index / Type / Source} instead of the
     * uppercase constants.
     */
    private JComboBox<SeedOverlay.ColorMode> buildColorModeCombo() {
        final JComboBox<SeedOverlay.ColorMode> combo =
                new JComboBox<>(SeedOverlay.ColorMode.values());
        combo.setSelectedItem(overlay.getColorMode());
        combo.setToolTipText("<HTML>How seeds are colored:" +
                "<dl>" +
                "<dt><b>Confidence</b></dt><dd>LUT sampled by the seed's confidence within the filter window.</dd>" +
                "<dt><b>Index</b></dt><dd>One distinct LUT slot per seed (e.g. for Distinct/Glasbey).</dd>" +
                "<dt><b>Type</b></dt><dd>Seeds sharing the same <i>type</i> share a slot.</dd>" +
                "<dt><b>Source</b></dt><dd>Seeds sharing the same <i>source</i> share a slot.</dd>" +
                "</dl>The confidence range still gates <i>visibility</i> in every mode.");
        combo.setRenderer(new DefaultListCellRenderer() {
            private static final long serialVersionUID = 1L;
            @Override
            public Component getListCellRendererComponent(final JList<?> list, final Object value,
                                                          final int index, final boolean isSelected,
                                                          final boolean cellHasFocus) {
                super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
                if (value instanceof SeedOverlay.ColorMode m) {
                    setText(switch (m) {
                        case CONFIDENCE -> "Confidence";
                        case INDEX -> "Index";
                        case TYPE -> "Type";
                        case SOURCE -> "Source";
                    });
                }
                return this;
            }
        });
        // Prevent the toolbar from stretching the combo to its full width.
        combo.setMaximumSize(combo.getPreferredSize());
        combo.addActionListener(e -> {
            if (updatingFromOverlay) return;
            overlay.setColorMode((SeedOverlay.ColorMode) combo.getSelectedItem());
        });
        return combo;
    }

    /**
     * Returns a {@link JPanel} wearing the L&amp;F-defined {@code ToolBar.border}
     * and a horizontal {@link BoxLayout}, so non-icon rows line up vertically
     * with adjacent {@link JToolBar}s
     */
    private static JPanel toolbarStyledRow() {
        final JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.LINE_AXIS));
        javax.swing.border.Border border = UIManager.getBorder("ToolBar.border");
        if (border == null) border = BorderFactory.createEmptyBorder(0, SNTUI.InternalUtils.MARGIN,
                0, SNTUI.InternalUtils.MARGIN);
        p.setBorder(border);
        p.setOpaque(false);
        return p;
    }

    /**
     * Either of the two confidence-limit slider rows. {@code lower=true} drives
     * the lower bound; {@code lower=false} drives the upper bound. Each row
     * keeps the bounds ordered ({@code low ≤ high}) by pushing the other slider
     * if the user crosses it. A {@link JSpinner} replaces the previous read-only
     * value label so the user can type/scroll an exact value (resolution 0.01,
     * matching the slider's integer step).
     */
    private JPanel buildSliderRow(final String labelText, final boolean lower) {
        final JPanel tb = toolbarStyledRow();
        final JLabel label = new JLabel(labelText);
        label.setToolTipText(lower
                ? "Hide seeds with confidence below this value"
                : "Hide seeds with confidence above this value");
        tb.add(label);

        final double initialValue = lower ? overlay.getLowConfidence() : overlay.getHighConfidence();
        final int initialPct = (int) Math.round(initialValue * 100);
        final JSlider slider = new JSlider(0, 100, initialPct);
        slider.setToolTipText(label.getToolTipText());
        final JSpinner spinner = GuiUtils.Fields.doubleSpinner(initialValue, 0.0, 1.0, 0.01, 2);
        spinner.setToolTipText(label.getToolTipText());

        // Slider -> overlay (canonical writer for confidence range). Also pushes
        // the partner slider if the user crosses it, and syncs our spinner.
        slider.addChangeListener(e -> {
            if (updatingFromOverlay) return;
            if (lower) {
                if (slider.getValue() > upperSlider.getValue()) {
                    upperSlider.setValue(slider.getValue());
                }
            } else {
                if (slider.getValue() < lowerSlider.getValue()) {
                    lowerSlider.setValue(slider.getValue());
                }
            }
            final double target = slider.getValue() / 100.0;
            if (((Number) spinner.getValue()).doubleValue() != target) {
                spinner.setValue(target);
            }
            overlay.setConfidenceRange(
                    lowerSlider.getValue() / 100.0,
                    upperSlider.getValue() / 100.0);
        });

        // Spinner -> slider (slider's own listener then drives the overlay and
        // partner-crossing logic). No-op when the rounded percentage matches.
        final ChangeListener spinnerListener = e -> {
            if (updatingFromOverlay) return;
            final double v = ((Number) spinner.getValue()).doubleValue();
            final int pct = (int) Math.round(v * 100);
            if (slider.getValue() != pct) slider.setValue(pct);
        };
        spinner.addChangeListener(spinnerListener);

        tb.add(slider);
        tb.add(spinner);

        if (lower) {
            lowerSlider = slider;
            lowerSpinner = spinner;
        } else {
            upperSlider = slider;
            upperSpinner = spinner;
        }
        return tb;
    }

    private JScrollPane buildTablePane() {
        tableModel = new SeedTableModel(overlay);
        seedTable = new JTable(tableModel) {
            private static final long serialVersionUID = 1L;
            @Override
            protected void paintComponent(final Graphics g) {
                super.paintComponent(g);
                if (getModel().getRowCount() != 0) return;
                paintEmptyStatePlaceholder((Graphics2D) g, this);
            }
        };
        seedTable.setAutoCreateRowSorter(true);
        seedTable.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        seedTable.setFillsViewportHeight(true);
        seedTable.setRowHeight(seedTable.getRowHeight() + 2);

        // Hide rows whose seed confidence is outside [low, high]. The filter reads the live bounds from the overlay
        // each call, so the sorter just needs to be told to re-evaluate when the model fires updates. The default
        // RowSorter behavior (sortsOnUpdates=false) suppresses filter re-evaluation on UPDATE events which is fine for
        // fireTableData-Changed (full reload re-filters anyway) but breaks for the fireTableRowsUpdated we now emit on
        // overlay changes (selection-preservation requirement, see SeedTableModel#onOverlayChanged).
        // setSortsOnUpdates(true) makes the sorter re-include/re-exclude rows on each UPDATE event without forcing a
        // full data-changed reset, so confidence-slider moves hide/show rows AND the selection survives
        @SuppressWarnings("unchecked") final TableRowSorter<SeedTableModel> sorter =
                (TableRowSorter<SeedTableModel>) seedTable.getRowSorter();
        sorter.setRowFilter(tableModel.confidenceRangeFilter());
        sorter.setSortsOnUpdates(true);
        tableSorter = sorter;

        // Color swatch follows the active color mode: chip sits next to the
        // column whose value drives the encoding (Conf / Type / Source), so
        // the chip's meaning is self-evident at a glance. INDEX mode has no
        // semantic anchor column and falls back to the X column. The
        // installation is re-run from refreshFromOverlay() whenever the
        // color mode changes.
        installSwatchOnEncodingColumn();

        // Bidirectional selection sync: table -> overlay
        seedTable.getSelectionModel().addListSelectionListener(e -> {
            if (e.getValueIsAdjusting() || updatingFromOverlay) return;
            pushTableSelectionToOverlay();
        });

        GuiUtils.Tables.installAlternatingRows(seedTable);

        // Double-click a row -> navigate the canvas to that seed (mirrors the
        // Bookmark Manager pattern). Editing is available via the toolbar
        // button and right-click menu; all cells are read-only, so there's
        // no need to skip "editable" cells.
        seedTable.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override
            public void mouseClicked(final java.awt.event.MouseEvent e) {
                if (e.getClickCount() != 2 || javax.swing.SwingUtilities.isRightMouseButton(e)) return;
                final int viewRow = seedTable.rowAtPoint(e.getPoint());
                if (viewRow < 0) return;
                navigateToRow(viewRow);
            }
        });

        // Context menu (right-click on a row): selection toggle, Edit, Delete,
        // column resize/reset (parity with the Bookmark Manager table menu).
        final JPopupMenu menu = new JPopupMenu();
        menu.add(GuiUtils.Tables.deselectSelectAllMenuItem(seedTable, null));
        menu.add(getSelectByCoverageMenu());
        menu.addSeparator();

        JMenuItem jmi = new JMenuItem("Edit...", IconFactory.menuIcon(IconFactory.GLYPH.PEN));
        jmi.setToolTipText("Edit selected seed(s)");
        jmi.addActionListener(e -> editSelected());
        menu.add(jmi);
        jmi = new JMenuItem("Delete...", IconFactory.menuIcon(IconFactory.GLYPH.TRASH));
        jmi.setToolTipText("Remove selected seed(s) from the overlay");
        jmi.addActionListener(e -> deleteSelected());
        menu.add(jmi);
        GuiUtils.MenuItems.addSeparator(menu, "Adjust:", "https://imagej.net/plugins/snt/seeds#contextual-menu");
        menu.add(getScaleConfidenceMenu());
        menu.add(getScaleRadiusMenu());
        GuiUtils.MenuItems.addSeparator(menu, "Combine:", "https://imagej.net/plugins/snt/seeds#contextual-menu");
        jmi = new JMenuItem("Merge by Distance...", IconFactory.menuIcon(IconFactory.GLYPH.ARROWS_TO_CIRCLE));
        jmi.setToolTipText("Merges nearby seeds, replacing them with centroids");
        jmi.addActionListener(e -> mergeSeeds());
        menu.add(jmi);
        jmi = new JMenuItem("Merge Selection into One", IconFactory.menuIcon(IconFactory.GLYPH.ARROWS_TO_CIRCLE));
        jmi.setToolTipText("Replaces the selected seeds (same channel and frame) with their centroid");
        jmi.addActionListener(e -> mergeSelectedSeeds());
        menu.add(jmi);
        jmi = new JMenuItem("Colocalize...", IconFactory.menuIcon(IconFactory.GLYPH.LINK));
        jmi.setToolTipText("<HTML>Adds a seed at the centroid of seeds from different channels that lie close "
                + "together<br>(same frame), e.g., maxima detected in each channel of a double label");
        jmi.addActionListener(e -> colocalizeSeeds());
        menu.add(jmi);
        GuiUtils.MenuItems.addSeparator(menu, "Analyze:", "https://imagej.net/plugins/snt/seeds#contextual-menu");
        jmi = new JMenuItem("Nearest Neighbor Distribution...", IconFactory.menuIcon(IconFactory.GLYPH.CHART));
        jmi.setToolTipText("Histogram of nearest-neighbor distances of the selected seeds (all listed seeds if "
                + "none is selected). Helps spot multiple hits on the same spot");
        jmi.addActionListener(e -> showNNDistribution());
        menu.add(jmi);
        GuiUtils.MenuItems.addSeparator(menu, "Seed Reviews:", "https://imagej.net/plugins/snt/curation#seed-review");
        menu.add(buildSendToCurationSubmenu());
        GuiUtils.MenuItems.addSeparator(menu, "Table Controls:", "https://imagej.net/plugins/snt/seeds#contextual-menu");

        menu.add(GuiUtils.Tables.resetAndResizeColumnsMenuItem(
                seedTable, () -> recordComment("Seed Manager: resizeColumns()"),
                seedColumnWidthFractions()));
        seedTable.setComponentPopupMenu(menu);

        final JScrollPane scroll = new JScrollPane(seedTable);
        scroll.setPreferredSize(new Dimension(250, 250)); // otherwise SNTUI resizes

        // Drag-and-drop: dropping CSV / ROI / labels-image files invokes the
        // corresponding import command. SNTUI has its own dialog-wide fileDrop
        // which runs later in the SNTUI constructor and recursively overwrites
        // drop targets on every child. We use the invokeLater wueueing so that
        // this FileDrop is installed last and wins (both for the initial
        // setDropTarget call and for subsequent HierarchyListener fires, e.g.
        // when the table is detached/docked).
        SwingUtilities.invokeLater(() -> new FileDrop(scroll,
                files -> SwingUtilities.invokeLater(() -> handleDroppedFiles(files))));

        // Detach / dock table  helper
        tableDetacher = new GuiUtils.Tables.DetachableTable(
                scroll, "Seeds", this::redockTableScroll,
                new Dimension(600, 320));
        tableDetacher.installMenuItem(menu);
        return scroll;
    }

    /** Cached singleton renderer reused as the chip is moved between columns. */
    private SwatchCellRenderer swatchRenderer;
    /**
     * Model index of the column currently hosting {@link #swatchRenderer},
     * or {@code -1} if the renderer hasn't been installed yet. Tracked so
     * that {@link #installSwatchOnEncodingColumn()} can detach the
     * renderer from the previous host before re-installing on the new one
     * (without this, switching color modes would leave a stale chip
     * column alongside the new one).
     */
    private int swatchHostModelIndex = -1;

    /**
     * Installs (or moves) the color-swatch renderer onto the column whose
     * value drives the active color encoding:
     * <ul>
     *   <li>CONFIDENCE → "Conf" column</li>
     *   <li>TYPE       → "Type" column</li>
     *   <li>SOURCE     → "Source" column</li>
     *   <li>INDEX      → "X" column (INDEX has no semantic
     *       anchor column, so this is the stable fallback)</li>
     * </ul>
     * Idempotent: if the swatch is already on the right column, this is a
     * no-op. Safe to call from any state — column lookups by model index
     * survive user-side column reordering.
     */
    private void installSwatchOnEncodingColumn() {
        final int target = colorEncodingModelIndex(overlay.getColorMode());
        if (target == swatchHostModelIndex) return; // already in place

        if (swatchRenderer == null) swatchRenderer = new SwatchCellRenderer();

        // Remove from the previous host (if any) so we don't leave a stale chip.
        if (swatchHostModelIndex >= 0) {
            final javax.swing.table.TableColumn prev = columnByModelIndex(swatchHostModelIndex);
            if (prev != null) prev.setCellRenderer(null);
        }
        // Install on the new host.
        final javax.swing.table.TableColumn next = columnByModelIndex(target);
        if (next != null) {
            next.setCellRenderer(swatchRenderer);
            swatchHostModelIndex = target;
            seedTable.repaint();
        }
    }

    /** Maps a color mode to the model-index of its encoding column. */
    private static int colorEncodingModelIndex(final SeedOverlay.ColorMode mode) {
        if (mode == null) return SeedTableModel.COL_X;
        return switch (mode) {
            case CONFIDENCE -> SeedTableModel.COL_CONFIDENCE;
            case TYPE -> SeedTableModel.COL_TYPE;
            case SOURCE -> SeedTableModel.COL_SOURCE;
            case INDEX -> SeedTableModel.COL_X; // fallback
        };
    }

    /**
     * Finds the {@link javax.swing.table.TableColumn} object whose underlying
     * model index matches {@code modelIndex}, regardless of any view-side
     * reordering the user has done. Returns {@code null} if no such column
     * exists (e.g. the column hasn't been added yet).
     */
    private javax.swing.table.TableColumn columnByModelIndex(final int modelIndex) {
        final java.util.Enumeration<javax.swing.table.TableColumn> cols =
                seedTable.getColumnModel().getColumns();
        while (cols.hasMoreElements()) {
            final javax.swing.table.TableColumn col = cols.nextElement();
            if (col.getModelIndex() == modelIndex) return col;
        }
        return null;
    }

    /**
     * Cached per-render-pass color-map state, owned by the
     * {@link SwatchCellRenderer}. Built lazily on the first cell paint after
     * an overlay change (which bumps {@link #swatchCacheGeneration}) and
     * reused for the rest of the pass.
     */
    private Map<SeedPoint, Integer> swatchIndexMap;
    /** Companion to {@link #swatchIndexMap} for TYPE / SOURCE color modes. */
    private Map<String, Integer> swatchCategoryOrdinals;
    /** Monotonic counter bumped whenever the swatch caches need rebuilding. */
    private int swatchCacheGeneration;
    /** Generation observed at last cache rebuild; rebuild when generations diverge. */
    private int swatchCacheBuilt = -1;
    /** Color mode observed at last cache rebuild; rebuild on mode change. */
    private SeedOverlay.ColorMode swatchCacheMode;

    /**
     * Invalidates the swatch color caches. Called from
     * {@link #refreshFromOverlay()} so that overlay add/remove/clear,
     * color-mode toggles, and confidence-range edits all force the next
     * paint to recompute. Cheap (single int bump); the actual rebuild
     * happens on demand in {@link SwatchCellRenderer}.
     */
    private void invalidateSwatchCaches() {
        swatchCacheGeneration++;
    }

    /**
     * Rebuilds the swatch caches for the current color mode. INDEX needs
     * the seed→position map (so two seeds at the same XY still get
     * distinct slots); TYPE and SOURCE need a sorted-key→ordinal map (so
     * distinct categories spread maximally across the LUT). CONFIDENCE
     * needs neither.
     */
    private void rebuildSwatchCaches() {
        final SeedOverlay.ColorMode mode = overlay.getColorMode();
        swatchCacheMode = mode;
        if (mode == SeedOverlay.ColorMode.INDEX) {
            final List<SeedPoint> all = overlay.list();
            swatchIndexMap = new HashMap<>(Math.max(16, all.size() * 2));
            for (int i = 0; i < all.size(); i++) swatchIndexMap.put(all.get(i), i);
            swatchCategoryOrdinals = null;
        } else if (mode == SeedOverlay.ColorMode.TYPE || mode == SeedOverlay.ColorMode.SOURCE) {
            final TreeSet<String> keys = new TreeSet<>();
            if (mode == SeedOverlay.ColorMode.TYPE) {
                for (final SeedPoint sp : overlay.list()) keys.add(sp.type);
            } else {
                for (final SeedPoint sp : overlay.list()) keys.add(sp.source);
            }
            swatchCategoryOrdinals = new HashMap<>(Math.max(16, keys.size() * 2));
            int i = 0;
            for (final String k : keys) swatchCategoryOrdinals.put(k, i++);
            swatchIndexMap = null;
        } else {
            swatchIndexMap = null;
            swatchCategoryOrdinals = null;
        }
        swatchCacheBuilt = swatchCacheGeneration;
    }

    /**
     * Renderer for the active color-encoding column's cells. Prepends a
     * small accent icon (via {@link IconFactory#accentIcon(Color, boolean)}
     * for visual consistency with other SNT tables) to the cell label,
     * colored to match what the seed receives on the canvas. The icon
     * sits left of the existing cell text
     */
    private final class SwatchCellRenderer extends javax.swing.table.DefaultTableCellRenderer {
        private static final long serialVersionUID = 1L;

        @Override
        public Component getTableCellRendererComponent(final JTable table, final Object value,
                                                       final boolean isSelected, final boolean hasFocus,
                                                       final int row, final int column) {
            final Component c = super.getTableCellRendererComponent(
                    table, value, isSelected, hasFocus, row, column);
            if (!(c instanceof JLabel label)) return c;
            label.setIcon(swatchIconFor(row));
            label.setHorizontalTextPosition(SwingConstants.RIGHT);
            label.setIconTextGap(6);
            // Assigned directly to a column: bypasses installAlternatingRows(), so stripe here (if the table is)
            GuiUtils.Tables.applyAlternatingRowColor(label, table, isSelected, row);
            return c;
        }

        /**
         * Looks up the seed for the given view row, computes its current
         * canvas color, and returns an {@link IconFactory#accentIcon}
         * filled with that color. Rebuilds the renderer-side color-map
         * caches if the overlay has fired changes since the last paint.
         */
        private javax.swing.Icon swatchIconFor(final int viewRow) {
            final int modelRow = seedTable.convertRowIndexToModel(viewRow);
            if (modelRow < 0 || modelRow >= overlay.size()) return null;
            final SeedPoint s = overlay.get(modelRow);
            final SeedOverlay.ColorMode mode = overlay.getColorMode();
            if (swatchCacheBuilt != swatchCacheGeneration || swatchCacheMode != mode) {
                rebuildSwatchCaches();
            }
            final Color col = SeedOverlayRenderer.colorForSeed(
                    overlay.getColorTable(), overlay.getUnknownConfidenceColor(), mode, s,
                    overlay.getLowConfidence(), overlay.getHighConfidence(),
                    1.0, swatchIndexMap, swatchCategoryOrdinals);
            return (col == null) ? null : IconFactory.accentIcon(col, true);
        }
    }

    private static void paintEmptyStatePlaceholder(final Graphics2D g2, final JTable table) {
        GuiUtils.setRenderingHints(g2);
        g2.setColor(GuiUtils.Colors.disabledComponentColor());
        final FontMetrics fm = g2.getFontMetrics();
        final Rectangle vis = table.getVisibleRect();
        final String[] lines = {
                "No seeds loaded.",
                "Use the Import menu or drop a file here.",
                "Supported: CSV | ROIs (.roi, .zip) | labels image (.tif)"
        };
        final int top = vis.y + Math.max(fm.getHeight() + 8, vis.height / 3);
        for (int i = 0; i < lines.length; i++) {
            final String s = lines[i];
            g2.drawString(s, vis.x + (vis.width - fm.stringWidth(s)) / 2, top + i * fm.getHeight());
        }
    }

    /** Imports seed points from a CSV file (used by SNTUI's drag-and-drop) */
    void importDroppedCsv(final File file) {
        dispatchCsvDrop(new File[] { file });
    }

    private void handleDroppedFiles(final File[] files) {
        if (files == null || files.length == 0) return;
        String kind = null;
        for (final File f : files) {
            final String k = classifyFile(f);
            if (k == null) {
                sntui.error(GuiUtils.Text.htmlLines("Unsupported file type: " + GuiUtils.Text.escapeHtml(f.getName()) + ".",
                        "Supported: .csv, .roi/.zip, .tif/.tiff."));
                return;
            }
            if (kind == null) kind = k;
            else if (!kind.equals(k)) {
                sntui.error("Please drop files of a single kind at a time (CSV, ROIs, or labels image).");
                return;
            }
        }
        switch (kind) {
            case "csv"    -> dispatchCsvDrop(files);
            case "roi"    -> dispatchRoiDrop(files);
            case "labels" -> dispatchLabelsDrop(files);
            default -> { /* unreachable */ }
        }
    }

    private static String classifyFile(final File f) {
        return switch (sc.fiji.snt.util.IOUtils.getType(f)) {
            case CSV -> "csv";
            case ROI, ZIP -> "roi";
            case IMAGE -> "labels";
            default -> null;
        };
    }

    private void dispatchCsvDrop(final File[] files) {
        if (files.length > 1) {
            SNTUtils.log("Multiple CSV files dropped; importing the first: " + files[0].getName());
        }
        final CommandService cs = getCommandService();
        if (cs == null) return;
        recordComment("Seed Manager: drag-and-drop CSV: " + files[0].getName());
        cs.run(ImportSeedPointsCmd.class, true, "csvFile", files[0], "replace", overlay.isEmpty());
    }

    private void dispatchRoiDrop(final File[] files) {
        RoiManager rm = RoiManager.getInstance2();
        if (rm == null) rm = new RoiManager();
        final int before = rm.getCount();
        for (final File f : files) rm.runCommand("Open", f.getAbsolutePath());
        if (rm.getCount() == before) {
            sntui.error("Could not load ROIs from the dropped file(s).");
            return;
        }
        recordComment("Seed Manager: drag-and-drop ROIs (" + files.length + " file(s))");
        loadFromROIs();
    }

    private void dispatchLabelsDrop(final File[] files) {
        if (files.length > 1) {
            SNTUtils.log("Multiple labels images dropped; opening the first: " + files[0].getName());
        }
        final ImagePlus imp = ImpUtils.open(files[0]);
        if (imp == null) {
            sntui.error("Could not open " + files[0].getName() + " as an image.");
            return;
        }
        imp.show();
        recordComment("Seed Manager: drag-and-drop labels image: " + files[0].getName());
        loadFromLabelsImage();
    }

    private void recordComment(final String comment) {
        if (sntui == null || sntui.getRecorder(false) == null) return;
        sntui.getRecorder(false).recordComment(comment);
    }

    /**
     * Re-attaches the table scroll pane to its original grid cell after a
     * dock. Invoked by the {@link GuiUtils.Tables.DetachableTable} helper:
     * GridBag constraints aren't preserved across remove/add so we replay the
     * cloned {@link GridBagConstraints} captured at build time.
     */
    private void redockTableScroll() {
        if (tableScroll == null || tableScrollGbc == null) return;
        add(tableScroll, tableScrollGbc);
        revalidate();
        repaint();
    }

    private void resizeColumns() {
        if (seedTable == null || tableModel == null) return;
        GuiUtils.Tables.resetColumnOrder(seedTable);
        GuiUtils.Tables.resizeColumns(seedTable, seedColumnWidthFractions());
    }

    /** Preferred column width fractions for the seed table */
    private float[] seedColumnWidthFractions() {
        // Columns: X, Y, Z, Conf, Radius, Type, Source
        return new float[]{0.11f, 0.11f, 0.11f, 0.11f, 0.12f, 0.18f, 0.26f};
    }

    /**
     * Navigates the canvas (all panes, when multi-pane) to the seed for a
     * given view row. Mirrors {@code BookmarkManager.goTo}: physical->voxel
     * coordinate conversion, optional channel/frame from the seed metadata,
     * and the visiting-zoom percentage selected on the bottom toolbar.
     */
    private void navigateToRow(final int viewRow) {
        if (viewRow < 0) return;
        final int modelRow = seedTable.convertRowIndexToModel(viewRow);
        if (modelRow < 0 || modelRow >= overlay.size()) return;
        goToSeed(overlay.get(modelRow));
    }

    private void goToSeed(final SeedPoint s) {
        if (s == null) return;

        if (snt.isStreamMode()) {
            final AbstractBigViewer viewer = sntui.getActiveBigViewer();
            if (viewer != null) {
                flyToSeed(viewer, s);
            } else if (!snt.isMaterializedCrop()){
                sntui.error("No image is currently open.");
                return;
            }
        }

        // Deferred to its own EDT event rather than run inline right after flyToSeed() above:
        // the Bdv/Bvv camera move is cheap (an affine transform, animated independently of the
        // EDT), while the classic-canvas half below is a synchronous, EDT-blocking repaint of
        // every path + the seed overlay. Chaining them in the same dispatch made the crop
        // visibly lag behind an already-moving viewer; queuing it separately lets that first
        // move actually paint before this heavier work starts.
        SwingUtilities.invokeLater(() -> goToSeedOnClassicCanvas(s));
    }

    private void goToSeedOnClassicCanvas(final SeedPoint s) {
        final ImagePlus imp = snt.getImagePlus();
        if (imp == null) {
            if (!snt.isStreamMode()) sntui.error("No image is currently open.");
            return;
        }
        final double sx = snt.getPixelWidth();
        final double sy = snt.getPixelHeight();
        final double sz = snt.getPixelDepth();
        // world -> pixel, in THIS canvas's own local grid (see SNT#getActiveCanvasPixelOffset()):
        // voxel = world / spacing + canvasOffset. Reduces to the world-origin-only correction
        // (BookmarkManager#worldToPixel) whenever no crop is materialized; also accounts for the
        // crop's own voxelMin shift otherwise - using getWorldOriginOffset() alone here would
        // mislocate every seed on a materialized crop's canvas (same bug as SeedOverlayRenderer)
        final PointInCanvas canvasOffset = snt.getActiveCanvasPixelOffset();
        final double vx = s.x / sx + canvasOffset.x;
        final double vy = s.y / sy + canvasOffset.y;
        final double vz = s.z / sz + canvasOffset.z;
        final int nz = imp.getNSlices();
        // Are we navigating to outside the image?
        if (vx < 0 || vx > imp.getWidth() || vy < 0 || vy > imp.getHeight() || vz < 0 || vz > nz) {
            sntui.error("Seed location is outside image dimensions.");
            return;
        }
        // Set channel/frame from seed if specified (-1 = unset -> keep current);
        // canonical voxel->slice mapping (1-based, clamped) shared by every pane so the side panes don't drift by one
        final int c = (s.channel >= 1) ? Math.min(s.channel, imp.getNChannels()) : imp.getC();
        final int t = (s.frame >= 1) ? Math.min(s.frame, imp.getNFrames()) : imp.getT();
        final int zSlice = voxelToSlice(vz, nz);
        imp.setPositionWithoutUpdate(c, zSlice, t); // do not paint canvas
        final double zoom = visitingZoom.fraction();
        ImpUtils.zoomTo(imp, zoom, (int) vx, (int) vy); // will trigger repaint
        if (!snt.getSinglePane()) {
            // Side panes show all Z by definition - no setPosition needed -
            // but the in-pane "depth" axis still uses the same voxel-to-slice
            // mapping for consistency with the main pane.
            final ImagePlus zyImp = snt.getImagePlus(SNT.ZY_PLANE);
            if (zyImp != null) ImpUtils.zoomTo(zyImp, zoom, voxelToSlice(vz, nz) - 1, (int) vy);
            final ImagePlus xzImp = snt.getImagePlus(SNT.XZ_PLANE);
            if (xzImp != null) ImpUtils.zoomTo(xzImp, zoom, (int) vx, voxelToSlice(vz, nz) - 1);
        }
    }

    /**
     * Maps a voxel-Z coordinate to a 1-based ImageJ slice index, clamped to
     * {@code [1, nSlices]}.
     */
    private static int voxelToSlice(final double vz, final int nSlices) {
        return Math.max(1, Math.min(nSlices, (int) Math.round(vz) + 1));
    }

    /**
     * Viewer mode: animates {@code viewer}'s camera to {@code s}'s world position.
     * Mirrors {@code BookmarkManager#flyTo(Bookmark)}.
     */
    private static void flyToSeed(final AbstractBigViewer viewer, final SeedPoint s) {
        final AffineTransform3D current = viewer.getViewerTransform();
        // screenPos = R * worldPos + t, so t_new = screenCentre - R * worldPos
        final double[] worldPos = {s.x, s.y, s.z};
        final double[] mapped = new double[3];
        current.apply(worldPos, mapped);
        final double rx = mapped[0] - current.get(0, 3);
        final double ry = mapped[1] - current.get(1, 3);
        final double rz = mapped[2] - current.get(2, 3);
        final double cX = viewer.getViewerWidth() / 2.0;
        final double cY = viewer.getViewerHeight() / 2.0;
        final AffineTransform3D target = current.copy();
        target.set(cX - rx, 0, 3);
        target.set(cY - ry, 1, 3);
        target.set(   - rz, 2, 3);
        viewer.setViewerTransform(target, 300);
        if (s.frame != SeedPoint.CT_UNSET && viewer.getCurrentTimepoint() != s.frame) {
            viewer.setCurrentTimepoint(s.frame);
        }
        viewer.showViewerMessage("Flying to seed");
    }

    // Bidirectional selection sync
    private void pushTableSelectionToOverlay() {
        final int[] viewRows = seedTable.getSelectedRows();
        final java.util.List<SeedPoint> selected = new java.util.ArrayList<>(viewRows.length);
        for (final int viewRow : viewRows) {
            final int modelRow = seedTable.convertRowIndexToModel(viewRow);
            if (modelRow >= 0 && modelRow < overlay.size()) {
                selected.add(overlay.get(modelRow));
            }
        }
        overlay.setSelectedSeeds(selected);
    }

    private void showNNDistribution() {
        final List<SeedPoint> pool = overlay.getSelectedSeeds().isEmpty() ? overlay.filtered()
                : new ArrayList<>(overlay.getSelectedSeeds());
        if (pool.size() < 2) {
            sntui.error("At least two seeds are required.");
            return;
        }
        final List<PointInImage> points = new ArrayList<>(pool.size());
        for (final SeedPoint sp : pool) points.add(sp.toPointInImage());
        new NodeStatistics<>(points).getHistogram(NodeStatistics.NEAREST_NEIGHBOR_DISTANCE)
                .show("Seeds NN Distances (N=" + pool.size() + ")");
    }

    private void pullOverlaySelectionToTable() {
        if (seedTable == null) return;
        final Set<SeedPoint> selected = overlay.getSelectedSeeds();
        seedTable.getSelectionModel().setValueIsAdjusting(true);
        try {
            seedTable.clearSelection();
            if (selected.isEmpty()) return;
            final int n = overlay.size();
            for (int i = 0; i < n; i++) {
                if (selected.contains(overlay.get(i))) {
                    final int viewRow = seedTable.convertRowIndexToView(i);
                    if (viewRow >= 0) seedTable.addRowSelectionInterval(viewRow, viewRow);
                }
            }
        } finally {
            seedTable.getSelectionModel().setValueIsAdjusting(false);
        }
    }

    // Refresh from overlay state. Package-private: also called from
    // SNTUI#updateMaterializationDependentControls() on crop materialize/dematerialize,
    // since the out-of-bounds count depends on the current image bounds/origin offset
    void refreshFromOverlay() {
        updatingFromOverlay = true;
        try {
            toggleVisibilityAction.putValue(Action.SELECTED_KEY, overlay.isVisible());
            updateCountLabel();
            final int loVal = (int) Math.round(overlay.getLowConfidence() * 100);
            final int hiVal = (int) Math.round(overlay.getHighConfidence() * 100);
            if (lowerSlider.getValue() != loVal) lowerSlider.setValue(loVal);
            if (upperSlider.getValue() != hiVal) upperSlider.setValue(hiVal);
            lowerSpinner.setValue(overlay.getLowConfidence());
            upperSpinner.setValue(overlay.getHighConfidence());
            if (colorModeCombo != null && colorModeCombo.getSelectedItem() != overlay.getColorMode()) {
                colorModeCombo.setSelectedItem(overlay.getColorMode());
            }
            // The row filter reads the live confidence bounds, but the sorter only re-applies it on row-update events
            // when there are active sort keys. With no sort applied (the default), moving a confidence slider would
            // leave rows in the wrong include/exclude state until *another* model event came in. Force a sort() here
            // so the filter is always re-evaluated against the current bounds before we then restore the selection
            // (which is view-row-based: filtered-out rows must already be excluded from the view at this point)
            if (tableSorter != null) tableSorter.sort();
            pullOverlaySelectionToTable();
            if (lutRamp != null) lutRamp.repaint();
            // Color mode / LUT / range may have changed: invalidate the swatch caches so the next cell paint rebuilds
            // them from the new state, and move the chip to whichever column the new color mode encodes
            // (nothing happens if the mode hasn't changed since the last refresh).
            invalidateSwatchCaches();
            installSwatchOnEncodingColumn();
        } finally {
            updatingFromOverlay = false;
        }
    }

    private void updateCountLabel() {
        final int total = overlay.size();
        final int shown = overlay.visibleSize();
        final String shownText;
        if (total == 0) {
            shownText = "No seeds loaded";
            countLabel.setIcon(null);
        } else if (shown == total) {
            shownText = String.format("All %,d seeds shown", total);
            countLabel.setIcon(null);
        } else {
            shownText = String.format("%,d of %,d shown", shown, total);
            countLabel.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.FILTER));
        }
        final int selected = overlay.getSelectedSeeds().size();
        final String baseText = (selected > 0) ? shownText + String.format(" | %,d selected", selected) : shownText;
        // Append a passive out-of-bounds indicator when applicable
        final int oob = countSeedsOutOfBounds();
        if (oob > 0) {
            final String imageType = (snt.isStreamMode()) ? "materialized crop" : "image";
            countLabel.setText(String.format(
                    "<html>%s &nbsp;·&nbsp; <span style='color:#E53E4D;'>⚠ %,d outside %s</span></html>",
                    baseText, oob, imageType));
            countLabel.setToolTipText(String.format(
                    "<HTML>%,d seed(s) lie outside the current image bounds.<br>" +
                    "Likely causes: Seeds were prepared for a different image, the image was<br>" +
                    "replaced or recalibrated, or coordinates were imported in the wrong units.<br>" +
                    "Use the table or canvas to inspect and remove them.", oob));
        } else {
            countLabel.setText(baseText);
            countLabel.setToolTipText(null);
        }
    }

    /**
     * Out-of-bounds seed count against the currently loaded image, or 0 if no
     * image is available (in which case the indicator stays silent).
     */
    private int countSeedsOutOfBounds() {
        if (snt.getImagePlus() == null) return 0;
        final boolean is3D = snt.getDepth() > 1;
        final long[] dims = new long[is3D ? 3 : 2];
        dims[0] = snt.getWidth();
        dims[1] = snt.getHeight();
        if (is3D) dims[2] = snt.getDepth();
        final double[] spacing = new double[dims.length];
        spacing[0] = snt.getPixelWidth();
        spacing[1] = snt.getPixelHeight();
        if (is3D) spacing[2] = snt.getPixelDepth();
        // Seeds are stored in world/calibrated coordinates; the current canvas (a materialized crop, a classic-mode
        // placeholder canvas built around the loaded paths' bounding box, or otherwise) may not be anchored at world
        // (0,0,0). SNT#getActiveCanvasPixelOffset() is the single, unified  pixel-space answer to "where is world
        // (0,0,0) on the CURRENT canvas" - it already folds in SNT#getWorldOriginOffset() (see
        // SNT#getMaterializedCropWorldBounds()'
        final PointInCanvas canvasOffset = snt.getActiveCanvasPixelOffset();
        final double[] offset = {-canvasOffset.x * spacing[0], -canvasOffset.y * spacing[1],
                (spacing.length > 2) ? -canvasOffset.z * spacing[2] : 0};
        return overlay.countOutOfBounds(dims, spacing, offset);
    }

    private JToolBar bottomToolbar() {
        final JButton impButton = GuiUtils.Buttons.OptionsButton(IconFactory.GLYPH.IMPORT, 1f, importMenu());
        impButton.setToolTipText("Import seeds");
        final JButton expButton = GuiUtils.Buttons.OptionsButton(IconFactory.GLYPH.EXPORT, 1f, exportMenu());
        expButton.setToolTipText("Export seeds");
        createButton = GuiUtils.Buttons.OptionsButton(IconFactory.GLYPH.PLUS, 1f, createMenu());
        createButton.setToolTipText("Compute seeds from tracings or image features");
        final JButton traceButton = GuiUtils.Buttons.OptionsButton(IconFactory.GLYPH.ROBOT, 1f, seedTracingMenu());
        traceButton.setToolTipText("Run auto-tracers from listed seeds.");
        // Sub-menu labels in SNTCommandFinder, see registerCommands()
        impButton.putClientProperty("cmdFinder", "Import Menu");
        expButton.putClientProperty("cmdFinder", "Export Menu");
        createButton.putClientProperty("cmdFinder", "Create Menu");
        traceButton.putClientProperty("cmdFinder", "Auto-trace Menu");

        // Visiting-zoom spinner (BookmarkManager parity): applied when
        // double-clicking a row to fly to the seed's location. Disabled whenever
        // there is no live ImagePlus (see #updateZoomControlsEnabled)
        zoomSpinner = visitingZoom.buildSpinner();
        final String tooltipSuffix = (snt.isStreamMode()) ? "\nin the materialized crop image" : "";
        zoomSpinner.setToolTipText( zoomSpinner.getToolTipText() + tooltipSuffix);
        zoomLabel = new JLabel("Visiting zoom level (%):");
        zoomLabel.setToolTipText(zoomSpinner.getToolTipText());

        resetZoomButton = GuiUtils.Buttons.undo(
                "<HTML>Resets level to two <i>Zoom In [+]</i> operations above the current image zoom");
        resetZoomButton.addActionListener(e -> {
            if (null == snt.getImagePlus()) {
                sntui.showStatus("Current zoom unknown: No image is loaded...", true);
            } else {
                visitingZoom.resetFor(snt.getImagePlus());
                zoomSpinner.setValue(visitingZoom.percentage());
            }
        });
        updateZoomControlsEnabled();

        final JToolBar tb = new JToolBar();
        tb.setFloatable(false);
        tb.add(impButton);
        tb.add(expButton);
        tb.addSeparator();
        tb.add(Box.createHorizontalGlue());
        tb.add(createButton);
        tb.add(traceButton);
        tb.addSeparator();
        tb.add(Box.createHorizontalGlue());
        tb.add(zoomLabel);
        tb.add(zoomSpinner);
        tb.add(resetZoomButton);
        bottomBar = tb;
        return tb;
    }

    /** Makes the menus of the bottom toolbar searchable in the Command Palette */
    protected void registerCommands(final SNTCommandFinder cmdFinder) {
        if (cmdFinder == null || bottomBar == null) return;
        final String tab = "Seeds tab";
        for (final java.awt.Component c : bottomBar.getComponents()) {
            if (c instanceof GuiUtils.Buttons.OptionsButton ob) {
                final String sub = (String) ob.getClientProperty("cmdFinder");
                cmdFinder.register(ob.popupMenu, (sub == null) ? List.of(tab) : List.of(tab, sub));
            }
        }
    }

    /**
     * Enables/disables the visiting-zoom controls based on whether a live {@link ImagePlus}
     * currently exists. Meaningless in Stream mode while no crop is materialized, since
     * {@code flyToSeed()} repositions the Bdv/Bvv camera without ever changing its zoom.
     * Called once at construction, and again by {@code SNTUI#updateMaterializationDependentControls()}
     * whenever Stream mode's materialized-crop state changes.
     */
    void updateZoomControlsEnabled() {
        final boolean enable = snt.getImagePlus() != null;
        if (zoomLabel != null) zoomLabel.setEnabled(enable);
        if (zoomSpinner != null) zoomSpinner.setEnabled(enable);
        if (resetZoomButton != null) resetZoomButton.setEnabled(enable);
    }

    /**
     * Invokes {@code AutotraceFromSeedsCmd}. If the user has any rows
     * selected in the table, the command is pre-populated with
     * {@code "Selection only"} as the source filter; otherwise the user's
     * choice in the harvester is honored (default: visible).
     */
    private void traceFromSeeds() {
        if (noSeedsError()) return;
        final CommandService cs = getCommandService();
        if (cs == null) return;
        final boolean hasSelection = !overlay.getSelectedSeeds().isEmpty();
        // Record intent. The CommandService.run call below pops the harvester
        // where the user can still adjust GWDT knobs; the comment documents
        // which seed-source we pre-targeted before the dialog opened.
        recordComment("Seed Manager: traceFromSeeds(source=" + (hasSelection ? "selection" : "harvester-default") + ")");
        if (hasSelection) {
            cs.run(sc.fiji.snt.plugin.AutotraceFromSeedsCmd.class, true,
                    "sourceFilter", sc.fiji.snt.plugin.AutotraceFromSeedsCmd.SOURCE_SELECTION);
        } else {
            cs.run(sc.fiji.snt.plugin.AutotraceFromSeedsCmd.class, true);
        }
    }

    /**
     * Invokes {@code AutotraceFromBinarySeedsCmd}. Binary/skeleton counterpart
     * of {@link #traceFromSeeds()}. Same selection-aware smart-targeting:
     * pre-populates {@code sourceFilter = "Selection only"} when rows are
     * selected; otherwise the harvester opens with its default of "Visible".
     */
    private void traceFromSeedsOnBinary() {
        if (noSeedsError()) return;
        final CommandService cs = getCommandService();
        if (cs == null) return;
        final boolean hasSelection = !overlay.getSelectedSeeds().isEmpty();
        recordComment("Seed Manager: traceFromSeedsOnBinary(source="
                + (hasSelection ? "selection" : "harvester-default") + ")");
        if (hasSelection) {
            cs.run(sc.fiji.snt.plugin.AutotraceFromBinarySeedsCmd.class, true,
                    "sourceFilter", sc.fiji.snt.plugin.AutotraceFromBinarySeedsCmd.SOURCE_SELECTION);
        } else {
            cs.run(sc.fiji.snt.plugin.AutotraceFromBinarySeedsCmd.class, true);
        }
    }

    private JPopupMenu importMenu() {
        final JPopupMenu menu = new JPopupMenu();
        GuiUtils.MenuItems.addSeparator(menu, "Import Seeds:", "https://imagej.net/plugins/snt/seeds#importing-seeds");
        JMenuItem jmi = new JMenuItem("From CSV File...", IconFactory.menuIcon(IconFactory.GLYPH.TABLE));
        jmi.setToolTipText("Loads seeds from tabular data");
        menu.add(jmi);
        jmi.addActionListener(e -> {
            final CommandService cs = getCommandService();
            // Pass no input map -> SciJava harvester prompts the user for the  CSV file + units + append flag
            if (cs != null) cs.run(ImportSeedPointsCmd.class, true);
        });
        jmi = new JMenuItem("From Labels/Masks Image...", IconFactory.menuIcon(IconFactory.GLYPH.IMAGE));
        jmi.setToolTipText("Extracts seeds from a segmented image as produced by e.g., cellpose, Labkit, StarDist, etc.");
        menu.add(jmi);
        jmi.addActionListener(e -> loadFromLabelsImage());
        jmi = new JMenuItem("From ROI Manager...", IconFactory.menuIcon(IconFactory.GLYPH.LIST_ALT));
        jmi.setToolTipText("Extracts seeds from ROI centroids");
        menu.add(jmi);
        jmi.addActionListener(e -> {
            final RoiManager rm = RoiManager.getInstance2();
            if (rm == null || rm.getCount() == 0) {
                sntui.error("ROI Manager is either closed or empty.");
                return;
            }
            loadFromROIs();
        });
        menu.addSeparator();
        jmi = new JMenuItem("From Workspace...", IconFactory.menuIcon(IconFactory.GLYPH.HOUSE_LAPTOP));
        jmi.setToolTipText("Loads stored seeds");
        menu.add(jmi);
        jmi.addActionListener(e -> loadFromSessionDir());
        return menu;
    }

    private JPopupMenu exportMenu() {
        final JPopupMenu menu = new JPopupMenu();
        GuiUtils.MenuItems.addSeparator(menu, "Export Seeds:", "https://imagej.net/plugins/snt/seeds#exporting-seeds");
        JMenuItem jmi = new JMenuItem("To CSV File...", IconFactory.menuIcon(IconFactory.GLYPH.TABLE));
        menu.add(jmi);
        jmi.addActionListener(e -> exportToFile());
        jmi = new JMenuItem("To ROI Manager...", IconFactory.menuIcon(IconFactory.GLYPH.LIST_ALT));
        jmi.setToolTipText( "Stores selected seed(s) (or all seeds when none are selected) in the ROI Manager.");
        menu.add(jmi);
        jmi.addActionListener(e -> {
            final RoiManager rm = RoiManager.getInstance2();
            if (rm != null && rm.getCount() > 0 && sntui.guiUtils.getConfirmation("Clear existing ROI Manager ROIs?",
                    "Clear ROI Manager")) {
                rm.reset();
            }
            saveToROIs();
        });
        menu.addSeparator();
        jmi = new JMenuItem("To Workspace...", IconFactory.menuIcon(IconFactory.GLYPH.HOUSE_LAPTOP));
        jmi.setToolTipText("Saves seeds to the current session as seeds.csv");
        menu.add(jmi);
        jmi.addActionListener(e -> saveToSessionDir());
        return menu;
    }

    private JButton createButton;
    private JToolBar bottomBar;

    /**
     * Shows a tip anchored to the "+" button, which lists the (probabilistic) seed detectors
     */
    public void showDiscoveryHint() {
        if (createButton == null) return;
        CalloutManager.showTip(createButton, "Probabilistic (seeded) detections of tips, tufts, swellings, maxima, "
                + "roots and somas are available from the + button. Detected seeds are listed in the table above and can be "
                + "filtered by confidence.", CalloutManager.AUTO, 15000);
    }

    private JPopupMenu createMenu() {
        final JPopupMenu menu = new JPopupMenu();
        final String hint = "Not sure which detector to use? Try <i>Auto-trace &gt; Guided Feature Detection...</i>";

        GuiUtils.MenuItems.addSeparator(menu, "Detectors on Traced Paths:", "https://imagej.net/plugins/snt/seeds#swellings-and-maxima");
        addDetectorItem(menu, "Detect Swellings (From Radii)...", GLYPH.DOTCIRCLE, Detector.SWELLINGS,
                "Detects boutons/varicosities along traced paths from\n" +
                        "radius (and, optionally, intensity) profiles. Requires fitted radii", null);
        addDetectorItem(menu, "Detect Maxima (Around Paths)...", GLYPH.MOUNTAIN, Detector.MAXIMA,
                "Detects intensity maxima (varicosities, spines, synaptic puncta)\n" +
                        "in annular cross-sections around traced paths. Requires the image", null);
        addDetectorItem(menu, "Detect Tufts...", GLYPH.BRANCH_CODE, Detector.TUFTS,
                "Detects clusters of nearby terminal branches (tufts)\n" +
                        "in the currently traced structure", null);
        addDetectorItem(menu, "Detect Roots...", GLYPH.ANCHOR, Detector.ROOTS,
                "Detects disconnected tracings that start close together,\n" +
                        "as if branching from a shared soma that wasn't imaged", null);

        GuiUtils.MenuItems.addSeparator(menu, "Detectors on Image:", "https://imagej.net/plugins/snt/seeds#somas");
        addDetectorItem(menu, "Detect Somas...", GLYPH.MARKER, Detector.SOMAS,
                "Detects cell bodies in the current image, adding one seed per detected soma", null);
        addDetectorItem(menu, "Detect Tips (Learn From Paths)...", GLYPH.CROSSHAIR, Detector.TIPS,
                "Detects the tips of neurites and other ramified structures in large volumes,\n" +
                        "learning the parameters from training paths", "detector, tracing free");
        addDetectorItem(menu, "Detect Tips (Saved Parameters)...", GLYPH.REDO, Detector.TIPS_SAVED,
                "Detects tips in the whole volume using parameters saved by the tip detection\n" +
                        "wizard, without training paths", "re-run, repeat, saved, tracing free");
        // Pointer for users that are unsure about which detector to use
        GuiUtils.MenuItems.addSeparator(menu, "<HTML><i>" + hint);
        return menu;
    }

    private void addDetectorItem(final JPopupMenu menu, final String label, final GLYPH icon, final Detector detector,
                                 final String tooltip, final String keywords) {
        final JMenuItem jmi = new JMenuItem(label, IconFactory.menuIcon(icon));
        jmi.setToolTipText(tooltip);
        if (keywords != null) jmi.putClientProperty("cmdFinder-keywords", keywords);
        jmi.addActionListener(e -> run(detector));
        menu.add(jmi);
    }

    private JPopupMenu seedTracingMenu() {
        final JPopupMenu menu = new JPopupMenu();

        GuiUtils.MenuItems.addSeparator(menu, "Seeds as Roots/Somata:", "https://imagej.net/plugins/snt/seeds#seeds-as-roots--somata");
        JMenuItem jmi = new JMenuItem("Intensity Image (One Tree per Seed)...");
        jmi.addActionListener(e -> traceFromSeeds());
        jmi.setToolTipText("<HTML>Runs GWDT auto-tracing with <b>each seed as a tree root</b>.<br>" +
                "Each filtered seed becomes the root of its own tree (the soma<br>" +
                "ROI strategy is ignored). Output is one tree per seed; failures<br>" +
                "(unreachable or background seeds) are logged to the Console.");
        menu.add(jmi);

        jmi = new JMenuItem("Binary/Skeleton Image (One Tree per Seed)...");
        jmi.addActionListener(e -> traceFromSeedsOnBinary());
        jmi.setToolTipText("<HTML>Runs skeleton-based auto-tracing with <b>each seed as a tree root</b>.<br>" +
                "Each filtered seed becomes the root of its own tree, extracted from the<br>" +
                "skeleton component connected to that seed. Suitable for cellpose/StarDist<br>" +
                "labels images and other pre-segmented data: one seed per labeled object<br>" +
                "produces one tree per object.");
        menu.add(jmi);

        GuiUtils.MenuItems.addSeparator(menu, "Seeds as Endpoints/Tips:", "https://imagej.net/plugins/snt/seeds#seeds-as-endpoints--tips");
        jmi = new JMenuItem("Intensity Image (Single Cell, Seeds as Tips)...");
        jmi.addActionListener(e -> traceToSeeds());
        jmi.setToolTipText("<HTML>Runs GWDT single-cell auto-tracing <b>toward seeded endpoints</b>.<br>" +
                "The soma ROI on the canvas (or its auto-detection) is the root;<br>" +
                "filtered seeds are the tips. Output is one tree connecting the<br>" +
                "soma to every reachable tip.");
        menu.add(jmi);

        jmi = new JMenuItem("Binary/Skeleton Image (Single Cell, Seeds as Tips)...");
        jmi.addActionListener(e -> traceToSeedsOnBinary());
        jmi.setToolTipText("<HTML>Runs skeleton-based single-cell auto-tracing <b>toward seeded endpoints</b>.<br>" +
                "The soma ROI on the canvas (or its auto-detection) is the root; the full<br>" +
                "skeleton tree is traced, then pruned to keep only paths on a root-to-tip<br>" +
                "route. Tips whose nearest skeleton node lies in a different connected<br>" +
                "component than the soma are reported as unreachable.");
        menu.add(jmi);

        GuiUtils.MenuItems.addSeparator(menu, "Seeds as Waypoints / Path Attractors:", "https://imagej.net/plugins/snt/seeds#seeds-as-waypoints--path-attractors");
        jmi = new JMenuItem("Intensity Image (Single Cell, Seeds as Waypoints)...");
        jmi.addActionListener(e -> traceThroughSeeds());
        jmi.setToolTipText("<HTML>Runs GWDT single-cell auto-tracing with <b>seeds as soft<br>" +
                "path attractors</b>. The soma ROI on the canvas (or its auto-<br>" +
                "detection) is the root; filtered seeds bias the GWDT cost map<br>" +
                "so the trace preferentially routes through (or near) them.<br>" +
                "Bias scales with each seed's confidence by default and is<br>" +
                "configurable in the harvester (source, strength, sphere radius).");
        menu.add(jmi);
        return menu;
    }

    /**
     * Invokes {@code AutotraceFromWaypointsCmd}. Pre-populates {@code sourceFilter}
     * with {@code "Selection only"} when the user has rows selected in the
     * table; otherwise the harvester opens with its default of "Visible".
     */
    private void traceThroughSeeds() {
        if (noSeedsError()) return;
        final CommandService cs = getCommandService();
        if (cs == null) return;
        final boolean hasSelection = !overlay.getSelectedSeeds().isEmpty();
        recordComment("Seed Manager: traceThroughSeeds(source="
                + (hasSelection ? "selection" : "harvester-default") + ")");
        if (hasSelection) {
            cs.run(sc.fiji.snt.plugin.AutotraceFromWaypointsCmd.class, true,
                    "sourceFilter", sc.fiji.snt.plugin.AutotraceFromWaypointsCmd.SOURCE_SELECTION);
        } else {
            cs.run(sc.fiji.snt.plugin.AutotraceFromWaypointsCmd.class, true);
        }
    }

    /**
     * Invokes {@code AutotraceFromTipsCmd}. Pre-populates {@code sourceFilter}
     * with {@code "Selection only"} when the user has rows selected in the
     * table (those become the tip set); otherwise the harvester opens with
     * its default of "Visible".
     */
    private void traceToSeeds() {
        if (noSeedsError()) return;
        final CommandService cs = getCommandService();
        if (cs == null) return;
        final boolean hasSelection = !overlay.getSelectedSeeds().isEmpty();
        recordComment("Seed Manager: traceToSeeds(source=" + (hasSelection ? "selection" : "harvester-default") + ")");
        if (hasSelection) {
            cs.run(sc.fiji.snt.plugin.AutotraceFromTipsCmd.class, true,
                    "sourceFilter", sc.fiji.snt.plugin.AutotraceFromTipsCmd.SOURCE_SELECTION);
        } else {
            cs.run(sc.fiji.snt.plugin.AutotraceFromTipsCmd.class, true);
        }
    }

    /**
     * Invokes {@code AutotraceFromBinaryTipsCmd}. Binary/skeleton counterpart
     * of {@link #traceToSeeds()}. Same selection-aware smart-targeting.
     */
    private void traceToSeedsOnBinary() {
        if (noSeedsError()) return;
        final CommandService cs = getCommandService();
        if (cs == null) return;
        final boolean hasSelection = !overlay.getSelectedSeeds().isEmpty();
        recordComment("Seed Manager: traceToSeedsOnBinary(source="
                + (hasSelection ? "selection" : "harvester-default") + ")");
        if (hasSelection) {
            cs.run(sc.fiji.snt.plugin.AutotraceFromBinaryTipsCmd.class, true,
                    "sourceFilter", sc.fiji.snt.plugin.AutotraceFromBinaryTipsCmd.SOURCE_SELECTION);
        } else {
            cs.run(sc.fiji.snt.plugin.AutotraceFromBinaryTipsCmd.class, true);
        }
    }

    private void loadFromSessionDir() {
        final File sessionDir = getSessionDir();
        if (sessionDir == null) {
            sntui.error("Session directory is not accessible.");
            return;
        }
        final File file = new File(sessionDir, "seeds.csv");
        if (!file.exists() || !file.canRead()) {
            sntui.error("No seeds.csv found in current session (" + sessionDir.getAbsolutePath() + ").");
            return;
        }
        final CommandService cs = getCommandService();
        if (cs != null)
            cs.run(ImportSeedPointsCmd.class, true,
                    "csvFile", file, // input file
                    "unitsChoice", ImportSeedPointsCmd.UNITS_PHYSICAL, // dropdown choice
                    "replace", overlay.isEmpty(), // append checkbox
                    // Resolve the MESSAGE-only HEADER so the InputHarvester sees no unresolved @Parameter and skips opening a dialog
                    "HEADER", null);
    }

    private void saveToSessionDir() {
        if (noSeedsError()) return;
        final File sessionDir = getSessionDir();
        if (sessionDir == null) {
            sntui.error("Session directory is not accessible.");
            return;
        }
        final File file = new File(sessionDir, "seeds.csv");
        if (file.exists() && !sntui.guiUtils.getConfirmation(
                "Overwrite existing seeds.csv in " + sessionDir.getName() + "?",
                "Overwrite Seeds?")) {
            return;
        }
        try {
            overlay.saveAs(file);
            SNTUtils.log("Exported " + overlay.size() + " seeds to " + file.getAbsolutePath());
            sntui.showStatus(String.format("%,d seed(s) exported to workspace", overlay.size()), true);
        } catch (final IOException ex) {
            sntui.error("Could not save seeds: " + ex.getMessage());
        }
    }

    /**
     * Opens the ROI-importer command. The harvester prompts for type label,
     * confidence (default 1.0), and append flag; the command reads the
     * RoiManager directly.
     */
    private void loadFromROIs() {
        final CommandService cs = getCommandService();
        if (cs != null) cs.run(LoadSeedsFromROIsCmd.class, true);
    }

    private void saveToROIs() {
        if (noSeedsError()) return;
        final List<SeedPoint> sel = getSelectedSeedsOrAllVisibleIfNoneSelected();
        final List<Roi> rois;
        try {
            rois = SeedRois.toRois(sel, snt.getImagePlus(), snt.getWorldOriginOffset());
        } catch (final Throwable ex) {
            sntui.error("Failed to convert seeds to ROIs: " + ex.getMessage());
            return;
        }
        if (rois.isEmpty()) {
            sntui.error("No ROIs could be produced from the " + sel.size() + " selected seeds.");
            return;
        }
        RoiManager rm = RoiManager.getInstance2();
        if (rm == null) rm = new RoiManager();
        rois.forEach(rm::addRoi);
        sntui.showStatus(String.format("%d ROI(s) exported", rois.size()), true);
    }

    /**
     * Opens the labels-image command. The harvester prompts for type label,
     * minimum confidence, and append flag; the labels image is picked
     * interactively via {@code ChooseDataset} inside the command.
     */
    private void loadFromLabelsImage() {
        final CommandService cs = getCommandService();
        if (cs != null) cs.run(LoadSeedsFromLabelsImageCmd.class, true);
    }

    /** mirrors {@code BookmarkManager#mergeBookmarks()}) */
    private void mergeSeeds() {
        if (noSeedsError()) return;
        final List<SeedPoint> candidates = getSelectedSeedsOrAllVisibleIfNoneSelected();
        if (candidates.size() < 2) {
            sntui.error("At least 2 seeds are required for merging.");
            return;
        }
        final Double threshold = sntui.guiUtils.getDouble(
                "<HTML>Max. distance between seeds to be merged (physical units):",
                "Merge Locations", 5.0);
        if (threshold == null || threshold <= 0) return;
        final Set<SeedPoint> allConsumed = new HashSet<>();
        final List<SeedPoint> allMerged = new ArrayList<>();
        // Closest pair first (centroid linkage): a single pass yields a stable result
        for (final List<SeedPoint> group : NodeStatistics.clusterByProximity(candidates, threshold,
                s -> List.of(s.channel, s.frame))) {
            allMerged.add(centroidOf(group));
            allConsumed.addAll(group);
        }
        if (allMerged.isEmpty()) {
            sntui.error("No seeds could be merged within the specified distance.");
            return;
        }
        applyMerge(allConsumed, allMerged, "merge(" + threshold + ")");
    }

    /**
     * Adds a seed at the centroid of seeds from different channels that lie close together (same frame).
     * Colocalized seeds are tagged as such, so that they can be filtered by type. The originals are kept or
     * replaced, as chosen by the user
     */
    private void colocalizeSeeds() {
        if (noSeedsError()) return;
        final List<SeedPoint> candidates = getSelectedSeedsOrAllVisibleIfNoneSelected().stream()
                .filter(s -> s.channel != SeedPoint.CT_UNSET).toList();
        if (candidates.stream().mapToInt(s -> s.channel).distinct().count() < 2) {
            sntui.error("Colocalization requires seeds from at least 2 channels (see the C column).");
            return;
        }
        final String[] choices = {"Keep originals and add centroids", "Replace originals with centroids"};
        final Object[] input = sntui.guiUtils.getChoiceAndDouble(
                "<HTML>Max. distance between colocalized seeds (physical units):", "Colocalize Seeds",
                choices, choices[0], 5.0);
        if (input == null) return;
        final double threshold = (Double) input[1];
        if (!(threshold > 0)) return;
        final boolean replace = choices[1].equals(input[0]);
        final List<SeedPoint> colocalized = new ArrayList<>();
        final Set<SeedPoint> consumed = new HashSet<>();
        for (final List<SeedPoint> group : NodeStatistics.matchAcrossPartitions(candidates, threshold,
                s -> s.channel, s -> s.frame, 2)) {
            colocalized.add(colocalizedSeed(group));
            consumed.addAll(group);
        }
        if (colocalized.isEmpty()) {
            sntui.error("No seeds colocalize within the specified distance.");
            return;
        }
        if (replace) overlay.removeAll(consumed);
        overlay.addAll(colocalized);
        sntui.showStatus(colocalized.size() + " colocalized seed(s) added", true);
        recordComment("Seed Manager: colocalize(" + threshold + ")");
    }

    /** Seed at the centroid of a group from different channels: channel unset, source lists the channels */
    private SeedPoint colocalizedSeed(final List<SeedPoint> group) {
        final double[] c = NodeStatistics.centroid(group);
        final double conf = group.stream().mapToDouble(s -> s.confidence).min().orElse(1d);
        final double radius = group.stream().mapToDouble(s -> s.radius).average().orElse(0d);
        final String channels = group.stream().mapToInt(s -> s.channel).distinct().sorted()
                .mapToObj(ch -> "C" + ch).collect(java.util.stream.Collectors.joining("+"));
        return new SeedPoint(c[0], c[1], c[2], conf, radius, SeedPoint.CT_UNSET, group.getFirst().frame,
                "colocalized", channels);
    }

    /** Merges the explicitly selected seeds (no distance criterion) */
    private void mergeSelectedSeeds() {
        if (noSeedsError()) return;
        final List<SeedPoint> group = new ArrayList<>(overlay.getSelectedSeeds());
        if (group.size() < 2) {
            sntui.error("Select at least 2 seeds to be merged.");
            return;
        }
        final SeedPoint first = group.getFirst();
        if (group.stream().anyMatch(s -> s.channel != first.channel || s.frame != first.frame)) {
            sntui.error("Selected seeds must share the same channel and frame.");
            return;
        }
        applyMerge(new HashSet<>(group), List.of(centroidOf(group)), "mergeSelection()");
    }

    /** Centroid of a group, inheriting channel, frame and type from its first member */
    private SeedPoint centroidOf(final List<SeedPoint> group) {
        final SeedPoint seed = group.getFirst();
        final double cx = group.stream().mapToDouble(s -> s.x).average().orElse(seed.x);
        final double cy = group.stream().mapToDouble(s -> s.y).average().orElse(seed.y);
        final double cz = group.stream().mapToDouble(s -> s.z).average().orElse(seed.z);
        final double cc = group.stream().mapToDouble(s -> s.confidence).average().orElse(seed.confidence);
        final double cr = group.stream().mapToDouble(s -> s.radius).average().orElse(seed.radius);
        return new SeedPoint(cx, cy, cz, cc, cr, seed.channel, seed.frame, seed.type, "merged");
    }

    private void applyMerge(final Set<SeedPoint> allConsumed, final List<SeedPoint> allMerged,
                            final String recordSuffix) {
        final String suffix = (allMerged.size() == 1) ? " entry" : " entries";
        if (!sntui.guiUtils.getConfirmation(
                allConsumed.size() + " seeds will be replaced by " + allMerged.size()
                        + " merged" + suffix + ". Proceed?", "Merge Seeds")) {
            return;
        }
        overlay.removeAll(allConsumed);
        overlay.addAll(allMerged);
        sntui.showStatus(allMerged.size() + " merged seed(s) created", true);
        recordComment("Seed Manager: " + recordSuffix);
    }

    /**
     * The detectors that add seeds, as offered by this panel's {@code +} menu and by the guided detection wizard
     */
    public enum Detector {
        /** Cell bodies, from the image ({@link SomaDetectorCmd}) */
        SOMAS(true, false),
        /** Tips of ramified structures, with parameters learned from training paths ({@link TipDetectionWizardCmd}) */
        TIPS(true, false),
        /** Tips, with saved parameters ({@link TipDetectionSavedCmd}) */
        TIPS_SAVED(true, false),
        /** Clusters of nearby terminal branches ({@link DetectTuftsCmd}) */
        TUFTS(false, true),
        /** Disconnected tracings that start close together ({@link RootDetectorCmd}) */
        ROOTS(false, true),
        /** Swellings from radius profiles of paths ({@link AlongPathDetectorCmd}) */
        SWELLINGS(false, true),
        /** Intensity maxima around paths ({@link PeripathDetectorCmd}) */
        MAXIMA(true, true);

        final boolean needsImage;
        final boolean needsPaths;

        Detector(final boolean needsImage, final boolean needsPaths) {
            this.needsImage = needsImage;
            this.needsPaths = needsPaths;
        }

        /** @return whether this detector operates on the image */
        public boolean needsImage() {
            return needsImage;
        }

        /** @return whether this detector operates on traced paths */
        public boolean needsPaths() {
            return needsPaths;
        }
    }

    /**
     * Checks whether a detector can run in the current state of the session, without any prompts
     *
     * @param detector the detector
     * @return null if the detector can run, otherwise a message describing what is missing
     */
    public String requirementProblem(final Detector detector) {
        if (detector.needsImage && !snt.accessToValidImageData())
            return "No valid image data available: this detector requires an image to be loaded.";
        if (!detector.needsPaths) return null;
        final List<Path> paths = sntui.getPathManager().getSelectedPaths(true);
        if (paths == null || paths.isEmpty()) return "There are no traced paths to scan.";
        // NB: a non-destructive fit ("Keep original path(s)" in the Fit Radii dialog, the default)
        // never puts radii on the path itself - only on its getFitted() flavor (see PathFitter#applyFit()).
        // Checking hasRadii() alone here would wrongly reject paths that AlongPathDetectorCmd's own
        // init() would happily pick up via its identical fitted-flavor fallback
        if (detector == Detector.SWELLINGS
                && paths.stream().noneMatch(p -> p.hasRadii() || (p.getFitted() != null && p.getFitted().hasRadii()))) {
            return "Swelling detection requires paths with fitted radii. Please fit radii first (Refine> menu).";
        }
        return null;
    }

    /**
     * Runs a detector, after notifying the user of unmet requirements (see {@link #requirementProblem(Detector)}).
     * Detectors that operate on traced paths scan the ones selected in the Path Manager or, if none is selected,
     * all of them. Swellings and maxima are pre-set to be added as seeds, so that the harvester only prompts for the
     * detection settings that matter here
     *
     * @param detector the detector
     */
    public void run(final Detector detector) {
        final String problem = requirementProblem(detector);
        if (problem != null) {
            sntui.error(problem);
            return;
        }
        final CommandService cs = getCommandService();
        if (cs == null) return;
        switch (detector) {
            case SOMAS -> cs.run(SomaDetectorCmd.class, true, "scopeChoice", SomaDetectorCmd.SCOPE_ALL,
                    "outputChoice", SomaDetectorCmd.OUTPUT_SEEDS, "HEADER", "");
            case TIPS -> cs.run(TipDetectionWizardCmd.class, true);
            case TIPS_SAVED -> cs.run(TipDetectionSavedCmd.class, true);
            case TUFTS -> runDetectorCmd(DetectTuftsCmd.class);
            case ROOTS -> runDetectorCmd(RootDetectorCmd.class);
            case SWELLINGS -> cs.run(AlongPathDetectorCmd.class, true, "paths",
                    sntui.getPathManager().getSelectedPaths(true), "outputChoice", AlongPathDetectorCmd.OUTPUT_SEEDS);
            case MAXIMA -> cs.run(PeripathDetectorCmd.class, true, "paths",
                    sntui.getPathManager().getSelectedPaths(true), "outputChoice", PeripathDetectorCmd.OUTPUT_SEEDS);
        }
    }

    private void runDetectorCmd(final Class<? extends CommonDynamicCmd> cmdClass) {
        final Collection<Tree> trees = sntui.getPathManager().getMultipleTrees();
        if (trees == null) { // user canceled prompt
            return;
        }
        if (trees.isEmpty()) {
            sntui.error("There are no traced paths to scan.");
            return;
        }
        final CommandService cs = getCommandService();
        if (cs != null) cs.run(cmdClass, true, "trees", trees);
    }

    private File getSessionDir() {
        final File workspaceDir = sntui.getOrPromptForWorkspace();
        if (workspaceDir == null)
            return null;
        if (snt.getPrefs().workspaceIsValid()) {
            final File sessionsDir = snt.getPrefs().getSessionsDir();
            final File latest = sc.fiji.snt.util.IOUtils.latestSession(sessionsDir);
            return (latest == null) ? sessionsDir : latest;
        }
        return null;
    }

    private CommandService getCommandService() {
        final CommandService cs = snt.getContext().getService(CommandService.class);
        if (cs == null) {
            sntui.error("Could not run command: CommandService unavailable.");
        }
        return cs;
    }

    private void exportToFile() {
        if (noSeedsError()) return;
        final File file = sntui.guiUtils.getSaveFile("Export Seed Points (CSV)",
                new File("seeds.csv"), "csv");
        if (file == null) return;
        try {
            overlay.saveAs(file);
            SNTUtils.log("Exported " + overlay.size() + " seeds to " + file.getAbsolutePath());
        } catch (final IOException ex) {
            sntui.error("Could not save seeds: " + ex.getMessage());
        }
    }
    
    /**
     * Groups stateful Swing {@link Action}s used by toolbar buttons and the
     * table context menu so they can be shared (and their enabled/selected
     * state mass-refreshed) from {@link #refreshFromOverlay}.
     */
    private Action toggleVisibilityAction() {
        final Action toggleVisibility = new AbstractAction("Show/hide seeds") {
            private static final long serialVersionUID = 1L;

            @Override
            public void actionPerformed(final ActionEvent e) {
                if (updatingFromOverlay) return;
                if (noSeedsError()) { // Reset the JToggleButton
                    putValue(Action.SELECTED_KEY, overlay.isVisible());
                    return;
                }
                overlay.setVisible(!overlay.isVisible());
            }
        };
        toggleVisibility.putValue(Action.SHORT_DESCRIPTION, "Show/hide seeds on canvas");
        toggleVisibility.putValue(Action.SELECTED_KEY, overlay.isVisible());
        return toggleVisibility;
    }

    /**
     * Dispatches the edit dialog dynamically:
     * <ul>
     *   <li>exactly 1 selection -> single-mode dialog (all 9 fields)
     *   <li>0 selections -> bulk mode over the rows currently shown in the
     *       table (i.e., after the confidence-range filter: what the user
     *       sees, not every seed in the overlay)
     *   <li>2+ selections -> bulk mode over the selected seeds
     * </ul>
     */
    private void editSelected() {
        if (noSeedsError()) return;

        final Set<SeedPoint> sel = overlay.getSelectedSeeds();
        if (sel.size() == 1) {
            final SeedPoint seed = sel.iterator().next();
            final int idx = overlay.indexOf(seed);
            if (idx >= 0) SeedPointEditDialog.editAt(sntui, overlay, idx);
            return;
        }
        final List<Integer> indices = new ArrayList<>();
        if (sel.isEmpty()) {
            // "No selection" = whatever rows are currently visible in the
            // table. Walk the sorter's view so we mirror exactly what the
            // user sees (in particular: rows hidden by the confidence-range
            // filter are excluded).
            final javax.swing.RowSorter<?> sorter =
                    (seedTable != null) ? seedTable.getRowSorter() : null;
            final int viewCount = (sorter != null)
                    ? sorter.getViewRowCount()
                    : ((seedTable != null) ? seedTable.getRowCount() : overlay.size());
            for (int v = 0; v < viewCount; v++) {
                final int modelRow = (sorter != null) ? sorter.convertRowIndexToModel(v) : v;
                if (modelRow >= 0 && modelRow < overlay.size()) indices.add(modelRow);
            }
        } else {
            for (final SeedPoint s : sel) {
                final int idx = overlay.indexOf(s);
                if (idx >= 0) indices.add(idx);
            }
        }
        if (indices.isEmpty()) {
            return;
        }
        SeedPointEditDialog.editBulk(sntui, overlay, indices);
    }

    private JMenu getScaleConfidenceMenu() {
        final JMenu menu = new JMenu("Scale Confidence");
        menu.setIcon(IconFactory.menuIcon('\uf338', true));
        JMenuItem jmi = new JMenuItem("Increase Confidence...", IconFactory.menuIcon(IconFactory.GLYPH.CARET_UP));
        jmi.setToolTipText("Scale up the confidence of selected seed(s) by a percentage");
        jmi.addActionListener(e -> scaleSelectedConfidence(true));
        menu.add(jmi);
        jmi = new JMenuItem("Decrease Confidence...", IconFactory.menuIcon(IconFactory.GLYPH.CARET_DOWN));
        jmi.setToolTipText("Scale down the confidence of selected seed(s) by a percentage");
        jmi.addActionListener(e -> scaleSelectedConfidence(false));
        menu.add(jmi);
        return menu;
    }

    private void scaleSelectedConfidence(final boolean increase) {
        if (noSeedsError()) return;
        final List<SeedPoint> targets = getSelectedSeedsOrAllVisibleIfNoneSelected();
        if (targets.isEmpty()) {
            sntui.error("No seeds selected.");
            return;
        }
        final String title = increase ? "Increase Confidence" : "Decrease Confidence";
        final Integer pct = sntui.guiUtils.getPercentage(
                "Scale confidence of " + targets.size() + " seed(s) by (%):", title, 10);
        if (pct == null || pct == 0) return;
        final double factor = increase ? 1 + pct / 100.0 : 1 - pct / 100.0;
        overlay.scaleConfidence(targets, factor);
    }

    private JMenu getScaleRadiusMenu() {
        final JMenu menu = new JMenu("Scale Radius");
        menu.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.CIRCLE));
        JMenuItem jmi = new JMenuItem("Increase Radius...", IconFactory.menuIcon(IconFactory.GLYPH.CARET_UP));
        jmi.setToolTipText("Scale up the radius of selected seed(s) by a percentage");
        jmi.addActionListener(e -> scaleSelectedRadius(true));
        menu.add(jmi);
        jmi = new JMenuItem("Decrease Radius...", IconFactory.menuIcon(IconFactory.GLYPH.CARET_DOWN));
        jmi.setToolTipText("Scale down the radius of selected seed(s) by a percentage");
        jmi.addActionListener(e -> scaleSelectedRadius(false));
        menu.add(jmi);
        return menu;
    }

    private void scaleSelectedRadius(final boolean increase) {
        if (noSeedsError()) return;
        final List<SeedPoint> targets = getSelectedSeedsOrAllVisibleIfNoneSelected();
        if (targets.isEmpty()) {
            sntui.error("No seeds selected.");
            return;
        }
        final String title = increase ? "Increase Radius" : "Decrease Radius";
        final Integer pct = sntui.guiUtils.getPercentage(
                "Scale radius of " + targets.size() + " seed(s) by (%):", title, 10);
        if (pct == null || pct == 0) return;
        final double factor = increase ? 1 + pct / 100.0 : 1 - pct / 100.0;
        overlay.scaleRadius(targets, factor);
    }


    private List<SeedPoint> getSelectedSeedsOrAllVisibleIfNoneSelected() {
        final Set<SeedPoint> sel = overlay.getSelectedSeeds();
        if (!sel.isEmpty()) return new ArrayList<>(sel);
        return visibleSeeds();
    }

    /**
     * @return the seeds backing the table rows currently shown, i.e. after
     * the confidence-range {@link RowFilter} installed on the table's
     * {@link javax.swing.RowSorter} has hidden out-of-range rows. Order
     * follows the current view (sorting/reordering), not the overlay's.
     */
    private List<SeedPoint> visibleSeeds() {
        final List<SeedPoint> visible = new ArrayList<>();
        final javax.swing.RowSorter<?> sorter = (seedTable != null) ? seedTable.getRowSorter() : null;
        final int viewCount = (sorter != null)
                ? sorter.getViewRowCount()
                : ((seedTable != null) ? seedTable.getRowCount() : overlay.size());
        for (int v = 0; v < viewCount; v++) {
            final int modelRow = (sorter != null) ? sorter.convertRowIndexToModel(v) : v;
            if (modelRow >= 0 && modelRow < overlay.size()) visible.add(overlay.get(modelRow));
        }
        return visible;
    }

    private JMenu getSelectByCoverageMenu() {
        final JMenu menu = new JMenu("Select by Path Coverage");
        menu.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.ROUTE));
        menu.setToolTipText("<HTML>Selects seeds currently shown by checking<br>" +
                "whether they have traced path node nearby");
        JMenuItem jmi = new JMenuItem("Select Covered", IconFactory.menuIcon(IconFactory.GLYPH.CIRCLE));
        jmi.setToolTipText("Selects seeds that already have a nearby traced path node");
        jmi.addActionListener(e -> selectByCoverage(true));
        menu.add(jmi);
        jmi = new JMenuItem("Select Uncovered", IconFactory.menuIcon(IconFactory.GLYPH.CIRCLE_XMARK));
        jmi.setToolTipText("Selects seeds with no nearby traced path node");
        jmi.addActionListener(e -> selectByCoverage(false));
        menu.add(jmi);
        return menu;
    }

    private void selectByCoverage(final boolean covered) {
        if (noSeedsError()) return;
        final List<SeedPoint> candidates = visibleSeeds();
        if (candidates.isEmpty()) {
            sntui.error("No seeds are currently shown (check the confidence-range filter).");
            return;
        }
        final KDTree<Object> pathTree = buildPathTree();
        final List<SeedPoint> matches = new ArrayList<>();
        for (final SeedPoint s : candidates) {
            final boolean isCovered = isCovered(s, pathTree);
            if (isCovered == covered) matches.add(s);
        }
        if (matches.isEmpty()) {
            sntui.error((covered)
                    ? "There are no covered seeds among those shown: All are uncovered."
                    : "There are no uncovered seeds among those shown: All are covered.");
        } else {
            overlay.setSelectedSeeds(matches);
            sntui.showStatus(String.format("%,d/%,d shown seed(s) %s", matches.size(), candidates.size(),
                    covered ? "covered" : "uncovered"), true);
        }
    }

    /**
     * @return {@code true} if {@code pathTree} has a node within {@link #coverageToleranceFor(SeedPoint)} of
     * {@code seed}; {@code false} if {@code pathTree} is {@code null} (no paths yet) or no node qualifies.
     */
    private boolean isCovered(final SeedPoint seed, final KDTree<Object> pathTree) {
        if (pathTree == null) return false;
        final Neighbor<double[], Object> hit = pathTree.nearest(new double[]{seed.x, seed.y, seed.z});
        return hit != null && hit.distance() <= coverageToleranceFor(seed);
    }

    /**
     * Builds a Smile {@link KDTree} indexing every node of every path in {@code snt}'s {@link PathAndFillManager}.
     * Returns {@code null} if there are no paths or no nodes. The value type is {@code Object} (we only need the
     * spatial query; we don't read the value back).
     */
    private KDTree<Object> buildPathTree() {
        final PathAndFillManager pafm = snt.getPathAndFillManager();
        if (pafm == null || pafm.size() == 0) return null;
        final List<double[]> coords = new ArrayList<>(1024);
        final List<Object> values = new ArrayList<>(1024);
        for (int i = 0; i < pafm.size(); i++) {
            final Path p = pafm.getPath(i);
            if (p == null) continue;
            final int sz = p.size();
            for (int j = 0; j < sz; j++) {
                coords.add(new double[]{p.getNode(j).x, p.getNode(j).y, p.getNode(j).z});
                values.add(Boolean.TRUE); // placeholder
            }
        }
        if (coords.isEmpty()) return null;
        return new KDTree<>(coords.toArray(new double[0][]), values.toArray());
    }

    /**
     * Physical-distance tolerance for declaring a seed "covered". Generous by
     * design: {@code max(seed.radius x 1.5, 3 x in-plane voxel size)}.
     */
    private double coverageToleranceFor(final SeedPoint seed) {
        final double seedScale = seed.radius * 1.5;
        final double voxelScale = 3.0 * Math.max(snt.getPixelWidth(), snt.getPixelHeight());
        return Math.max(seedScale, voxelScale);
    }

    private boolean noSeedsError() {
        if (overlay.isEmpty()) {
            sntui.error("No seeds exist. Import or generate seeds first.");
            return true;
        }
        return false;
    }

    private void deleteSelected() {
        if (noSeedsError()) return;
        final Set<SeedPoint> sel = overlay.getSelectedSeeds();
        if (sel.isEmpty()) {
            final List<SeedPoint> visible = visibleSeeds();
            if (visible.isEmpty()) {
                sntui.error("No seeds are currently shown (check the confidence-range filter).");
                return;
            }
            final boolean allShown = visible.size() == overlay.size();
            final String msg = (allShown)
                    ? "Remove all " + overlay.size() + " seed(s)?"
                    : "Remove " + visible.size() + " shown seed(s)? " + (overlay.size() - visible.size())
                    + " seed(s) hidden by the confidence-range filter will be kept.";
            final String ttl = (allShown) ? "Clear Seed Overlay?" : "Delete " + visible.size() + " Seed(s)?";
            if (sntui.guiUtils.getConfirmation(msg, ttl)) {
                if (allShown) overlay.clear();
                else overlay.removeAll(visible);
            }
            return;
        }
        if (sntui.guiUtils.getConfirmation("Delete " + sel.size() + " selected seed(s)?", "Delete Selected Seeds?")) {
            overlay.removeSelected();
        }
    }

    private JMenu buildSendToCurationSubmenu() {
        final JMenu sub = new JMenu("Send to Curation Assistant");
        sub.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.USER_DOCTOR));
        sub.setToolTipText("<HTML>Append the seeds currently selected in this table to the<br>" +
                "Curation Assistant's warnings list at the chosen severity.<br>" +
                "Useful for flagging detector candidates for human review.");
        for (final PlausibilityCheck.Severity sev : PlausibilityCheck.Severity.values()) {
            final String label = switch (sev) {
                case INFO -> "As Advisory Note";
                case WARNING -> "As Warning";
                case ERROR -> "As Error";
            };
            final JMenuItem item = new JMenuItem(label,
                    IconFactory.accentIcon(CurationManager.severityColor(sev), true));
            item.addActionListener(e -> sendSelectedToCuration(sev));
            sub.add(item);
        }
        return sub;
    }

    /**
     * Materializes the table's currently-selected rows as
     * {@link PlausibilityCheck.Warning} entries and hands them to the
     * Curation Assistant via {@link CurationManager#addWarnings(List)}.
     * Selection is required (no fallback to visible rows) because appending
     * to the Assistant's log is a one-way action: there's no bulk-delete on
     * the receiving end, so accidentally flooding it would be quite annoying.
     */
    private void sendSelectedToCuration(final PlausibilityCheck.Severity severity) {
        if (noSeedsError()) return;
        final Set<SeedPoint> sel = overlay.getSelectedSeeds();
        if (sel.isEmpty()) {
            sntui.error("Select one or more rows in the Seeds table first.");
            return;
        }
        final CurationManager cm = sntui.getCurationManager();
        if (cm == null) {
            sntui.error("Curation Assistant is not available.");
            return;
        }
        final List<PlausibilityCheck.Warning> warnings = new ArrayList<>(sel.size());
        for (final SeedPoint s : sel) {
            final String message = String.format(
                    "Seed candidate — confidence %.2f, type=%s, source=%s",
                    s.confidence,
                    s.type.isEmpty() ? "—" : s.type,
                    s.source.isEmpty() ? "—" : s.source);
            warnings.add(new PlausibilityCheck.Warning(
                    "Seed Review",
                    severity,
                    message,
                    new PointInImage(s.x, s.y, s.z),
                    java.util.Collections.emptyList(),
                    s.confidence,
                    0.0));
        }
        cm.addWarnings(warnings);
        recordComment("Seed Manager: sendSelectedToCuration(" + severity + ", n=" + warnings.size() + ")");
        sntui.selectTab("Assistant");
        sntui.showStatus(String.format("Sent %,d seed(s) to Curation Assistant as %s.",
                warnings.size(), severity), true);
    }

    /**
     * Small component that paints a horizontal ramp of the active LUT,
     * darkened outside the [low, high] window so users see the effective
     * mapping at a glance.
     */
    private static final class LutRamp extends JComponent {
        private static final long serialVersionUID = 1L;
        private static final int RAMP_HEIGHT = (int) GuiUtils.uiFontSize();
        private final java.util.function.Supplier<ColorTable> tableSupplier;
        private final java.util.function.DoubleSupplier lowSupplier;
        private final java.util.function.DoubleSupplier highSupplier;

        LutRamp(final java.util.function.Supplier<ColorTable> table,
                final java.util.function.DoubleSupplier low,
                final java.util.function.DoubleSupplier high) {
            this.tableSupplier = table;
            this.lowSupplier = low;
            this.highSupplier = high;
            setPreferredSize(new Dimension(150, RAMP_HEIGHT));
            setMinimumSize(new Dimension(50, RAMP_HEIGHT));
            setBorder(new FlatRoundBorder());
        }

        @Override
        protected void paintComponent(final Graphics g0) {
            // Work on a copy so the clip we install for the rounded corners doesn't leak to subsequent painting
            final Graphics2D g = (Graphics2D) g0.create();
            try {
                final int w = getWidth();
                final int h = getHeight();
                final ColorTable table = tableSupplier.get();
                if (table == null || w <= 0 || h <= 0) return;

                // Clip the gradient + dim overlays to the interior of FlatRoundBorder.
                // Insetting by the border insets confines painting to the content area, and reducing the arc by the
                // same amount keeps the inner corner correct (shrinking a rounded rect inward by d reduces the corner
                // arc by d)
                int arc = UIManager.getInt("Component.arc");
                if (arc <= 0) arc = 6;
                final java.awt.Insets bi = getInsets();
                final float innerArc = Math.max(0, arc - bi.left);
                GuiUtils.setRenderingHints(g);
                g.clip(new java.awt.geom.RoundRectangle2D.Float(
                        bi.left, bi.top,
                        w - bi.left - bi.right,
                        h - bi.top - bi.bottom,
                        innerArc, innerArc));
                final int cx = bi.left;
                final int cy = bi.top;
                final int cw = w - bi.left - bi.right;
                final int ch = h - bi.top - bi.bottom;
                final int len = table.getLength();
                for (int x = 0; x < cw; x++) {
                    final double t = (double) x / Math.max(1, cw - 1);
                    int idx = (int) Math.round(t * (len - 1));
                    if (idx < 0) idx = 0;
                    else if (idx >= len) idx = len - 1;
                    final int r = table.get(ColorTable.RED, idx);
                    final int gr = table.get(ColorTable.GREEN, idx);
                    final int b = table.get(ColorTable.BLUE, idx);
                    g.setColor(new Color(r, gr, b));
                    g.fillRect(cx + x, cy, 1, ch);
                }
                // Dim the regions outside [low, high]
                final double low = lowSupplier.getAsDouble();
                final double high = highSupplier.getAsDouble();
                g.setColor(new Color(0, 0, 0, 120));
                final int lowX = (int) Math.round(low * cw);
                final int highX = (int) Math.round(high * cw);
                if (lowX > 0) g.fillRect(cx, cy, lowX, ch);
                if (highX < cw) g.fillRect(cx + highX, cy, cw - highX, ch);
            } finally {
                g.dispose();
            }
        }
    }
}
