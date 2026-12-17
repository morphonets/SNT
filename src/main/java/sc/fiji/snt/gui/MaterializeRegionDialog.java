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

package sc.fiji.snt.gui;

import ij.measure.Calibration;
import sc.fiji.snt.*;
import sc.fiji.snt.util.BoundingBox;
import sc.fiji.snt.util.PointInImage;
import sc.fiji.snt.util.SNTPoint;
import sc.fiji.snt.viewer.AbstractBigViewer;
import sc.fiji.snt.viewer.RegionSelector;
import sc.fiji.snt.viewer.ViewerMaterializer;

import javax.swing.*;
import java.awt.*;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An interactive prompt for {@link SNTUI}'s "Materialize Region" command (Stream mode only): lets the user define the
 * crop's size, center, and padding, with a live dimension/RAM estimate, then resolves the whole configuration into one
 * {@link BoundingBox} for  {@link SNT#materializeDisplayCanvas(BoundingBox)}.
 */
public class MaterializeRegionDialog extends JDialog {

	static { net.imagej.patcher.LegacyInjector.preinit(); } // required for _every_ class that imports ij. classes

	private static final long serialVersionUID = 1L;

	// Used to warn that materialization of a streamed crop may take a while
	public static final long LARGE_MATERIALIZATION_WARN_BYTES = 500_000_000L; // 500 MB
	public static final String LARGE_MATERIALIZATION_WARN_BYTES_STRING = "500MB";

	private static final String SIZE_AUTO_ALL = "Auto-bounds: All paths";
	private static final String SIZE_AUTO_SELECTED = "Auto-bounds: Selected paths";
	private static final String SIZE_OTHER = "Other...";
	// Viewers that are not linked to an SNT session: the whole volume at the selected resolution level
	private static final String SIZE_FULL = "Full volume";

	private static final String PREF_SIZE_CHOICE = "mrd.sizechoice";
	private static final String PREF_SIZE_X = "mrd.xsize";
	private static final String PREF_SIZE_Y = "mrd.ysize";
	private static final String PREF_SIZE_Z = "mrd.zsize";
	private static final String PREF_CENTER_CHOICE = "mrd.centerchoice";
	private static final String PREF_SCOPE_CHOICE = "mrd.scopechoice";

	private static final String SCOPE_MAIN = "Main image (CT position being traced)";
	private static final String SCOPE_SECONDARY = "Secondary layer";
	// Viewers that are not linked to an SNT session
	private static final String SCOPE_CURRENT_SOURCE = "Current source";
	private static final String SCOPE_ALL_SOURCES = "All sources (as channels)";

	// To add a preset: Add one entry here
	private static final Map<String, int[]> SIZE_PRESETS = new LinkedHashMap<>();
	static {
		SIZE_PRESETS.put("Preset: 1024x1024x512 px", new int[] { 1024, 1024, 512 });
		SIZE_PRESETS.put("Preset: 2048x2048x512 px", new int[] { 2048, 2048, 512 });
		SIZE_PRESETS.put("Preset: 1024x1024x1024 px", new int[] { 1024, 1024, 1024 });
		SIZE_PRESETS.put("Preset: 2048x2048x1024 px", new int[] { 2048, 2048, 1024 });
	}

	private static final String CENTER_AUTO = "Auto";
	private static final String CENTER_SCENE = "Center of scene (current view; falls back to Auto if unavailable)";
	private static final String CENTER_OTHER = "Other...";

	// Wide enough for this dialog's own content (three X/Y/Z fields plus labels) without forcing the
	// window wider just to fit a one-line status message: long messages wrap onto further lines
	// instead of being clipped or growing the dialog every time updateEstimate() runs
	private static final int STATUS_LABEL_MAX_WIDTH = 420;

	// Below this, in XY only, the resolved crop is unlikely to provide useful editing context (e.g.
	// a single-node selection with no padding resolves to a valid but 1-2 px cube). Z is deliberately
	// excluded: a thin/2D slab (e.g. depth 1) is a legitimate, intentional choice
	private static final long MIN_USEFUL_XY_PX = 100;

	private final Backend backend;
	private boolean succeeded;
	private BoundingBox resolvedBox;
	// The last successfully resolved estimate from updateEstimate(), i.e. exactly what will be read
	// if "Materialize" is pressed right now: -1 if not yet resolved to a valid estimate
	private long estimatedBytes = -1;
	// Guards against re-entrant calls: updateEstimate() writes resolved values back into read-only preview fields
	// via XYZFieldsPanel#setValue(...), which itself fires the very same change listener that calls updateEstimate()
	// without this guard that would recurse.
	private boolean updatingEstimate;

	// Lazily-computed bounding boxes of "all paths"/"selected paths", in raw (uncalibrated-spacing) world units, i.e.
	// before setSpacing()/expand() are applied by callers. This dialog is modal, so the path selection cannot change
	// while it is open recomputing. Computed once, reused for the rest of this dialog's lifetime. null means
	// "no such paths" (not "not yet computed")
	private BoundingBox allPathsBox;
	private BoundingBox selectedPathsBox;

	private final JComboBox<String> scopeCombo;
	private final JComboBox<String> levelCombo;
	// Set while levelCombo is being repopulated, so that its listener is ignored
	private boolean updatingLevels;
	// The level that the size fields currently refer to
	private int currentLevel;
	private final JComboBox<String> sizeCombo;
	private final JButton pickButton;
	// Set by pickButton: the dialog hides itself so that the viewer can take input
	private boolean pickRequested;
	private final XYZFieldsPanel sizeFields; // pixel units
	private final JComboBox<String> centerCombo;
	private final XYZFieldsPanel centerFields; // calibrated units
	private final XYZFieldsPanel paddingFields; // calibrated units
	private final JLabel statusLabel;
	private final JCheckBox fastMaterializationCheckBox;
	private final JButton okButton;
	private final JButton cancelButton;

	public MaterializeRegionDialog(final SNTUI ui, final SNT plugin) {
		this(new SntBackend(ui, plugin));
	}

	/**
	 * Dialog for a viewer that is not linked to an SNT session: there are no paths to define the region, and the
	 * result is read with {@link ViewerMaterializer}
	 *
	 * @param viewer the viewer
	 */
	public MaterializeRegionDialog(final AbstractBigViewer viewer) {
		this(new ViewerBackend(viewer));
	}

	private MaterializeRegionDialog(final Backend backend) {
		super(backend.owner(), "Materialize Region...", Dialog.ModalityType.APPLICATION_MODAL);
		this.backend = backend;
		final boolean standalone = backend.isStandalone();

		scopeCombo = new JComboBox<>(backend.scopes().toArray(new String[0]));
		scopeCombo.setToolTipText("<HTML><div WIDTH=500>Which data source to crop pixel data from. " +
				"To materialize a different channel, frame, or dataset, first make it the one being traced " +
				"(i.e., switch the active source in BDV/BVV and start a path on it), then reopen this dialog.");
		if (standalone) scopeCombo.setToolTipText("<HTML><div WIDTH=500>Which source(s) to read pixel data from. " +
				"To materialize a different channel, first make it the current source in the viewer, then reopen " +
				"this dialog. All sources are assumed to share the same voxel grid.");

		levelCombo = new JComboBox<>();
		levelCombo.setToolTipText("<HTML><div WIDTH=500>The resolution level to read the region from. Coarser levels "
				+ "need much less memory, so that a larger region (or the whole volume) can be processed in memory. "
				+ "Dimensions are in pixels of the selected level. The level is recorded in the image, so that "
				+ "items derived from it (ROIs, masks) can be mapped to other levels.");

		final List<String> sizeItems = new ArrayList<>();
		if (!standalone) sizeItems.addAll(List.of(SIZE_AUTO_ALL, SIZE_AUTO_SELECTED));
		else if (backend.volumeBox() != null) sizeItems.add(SIZE_FULL);
		sizeItems.addAll(SIZE_PRESETS.keySet());
		sizeItems.add(SIZE_OTHER);
		sizeCombo = new JComboBox<>(sizeItems.toArray(new String[0]));
		pickButton = new JButton("Select in viewer...");
		pickButton.setEnabled(RegionSelector.of(backend.viewer()) != null);
		pickButton.setToolTipText(pickButton.isEnabled()
				? "<HTML><div WIDTH=500>Draw the region as a box in the viewer. Dimensions and center are set "
						+ "to the selected box and padding to 0"
				: "<HTML><div WIDTH=500>Only available when the data is displayed in BDV or BVV");
		sizeFields = new XYZFieldsPanel("X (px)", "Y (px)", "Z (px)");
		centerCombo = new JComboBox<>(standalone ? new String[] { CENTER_SCENE, CENTER_OTHER }
				: new String[] { CENTER_AUTO, CENTER_SCENE, CENTER_OTHER });
		final String unit = backend.unit();
		centerFields = new XYZFieldsPanel("X (" + unit + ")", "Y (" + unit + ")", "Z (" + unit + ")");
		paddingFields = new XYZFieldsPanel("X (" + unit + ")", "Y (" + unit + ")", "Z (" + unit + ")");
		statusLabel = new JLabel();
		fastMaterializationCheckBox = new JCheckBox("Fast materialization");
		fastMaterializationCheckBox.setToolTipText("<HTML><div WIDTH=500>Copies the crop's pixel data in a single, " +
				"multithreaded pass, instead of the slower (but more thoroughly tested) two-pass copy used otherwise." +
				"<br>" +
				"Falls back to the slow copy automatically if the fast one fails for any reason. Uncheck if a " +
				"materialized crop is ever suspected of being wrong.");
		loadPrefs();

		if (backend.selectedPaths().isEmpty()) {
			sizeCombo.removeItem(SIZE_AUTO_SELECTED);
		}
		restoreChoices();
		populateLevels();

		okButton = new JButton("Materialize");
		okButton.addActionListener(e -> {
			final StringBuilder error = new StringBuilder();
			resolvedBox = resolveBoundingBox(error);
			if (resolvedBox == null) {
				new GuiUtils(this).error(error.toString(), "Invalid Region");
				return;
			}
			succeeded = true;
			savePrefs();
			dispose();
		});
		cancelButton = new JButton("Cancel");
		cancelButton.addActionListener(e -> {
			succeeded = false;
			dispose();
		});

		scopeCombo.addActionListener(e -> {
			populateLevels();
			updateEstimate();
		});
		levelCombo.addActionListener(e -> levelChoiceChanged());
		sizeCombo.addActionListener(e -> sizeChoiceChanged());
		pickButton.addActionListener(e -> {
			if (isPathInProgress()) {
				new GuiUtils(this).error("A path is being traced. Finish or cancel it first: the box "
						+ "selection shares mouse input with tracing.", "Path In Progress");
				return;
			}
			pickRequested = true;
			setVisible(false); // releases the modal wait below
		});
		centerCombo.addActionListener(e -> centerChoiceChanged());
		sizeFields.addChangeListener(this::updateEstimate);
		centerFields.addChangeListener(this::updateEstimate);
		paddingFields.addChangeListener(this::updateEstimate);

		assembleDialog();
		addComponentListener(new ComponentAdapter() {
			@Override
			public void componentResized(final ComponentEvent e) {
				statusLabel.setText(
						statusLabel.getText().replaceFirst("(?i)(width:)\\d+", "$1" + getStatusLabelMaxWidth()));
			}
		});
		sizeChoiceChanged(); // also triggers the first updateEstimate()
		setLocationRelativeTo(backend.owner());
		setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
		pack();
		// A modal dialog would block the viewer: while picking, it is hidden and shown again afterward
		while (true) {
			setVisible(true);
			if (!pickRequested) break;
			pickRequested = false;
			pickRegionWhileHidden();
		}
	}

	/**
	 * @return the bounding box of every loaded path, or {@code null} if there are none
	 */
	private BoundingBox allPathsBox() {
		if (allPathsBox == null) {
			final Collection<Path> paths = backend.allPaths();
			if (!paths.isEmpty()) allPathsBox = new Tree(new ArrayList<>(paths)).getBoundingBox();
		}
		return allPathsBox;
	}

	/**
	 * @return the bounding box of the currently selected paths, or {@code null} if none are selected
	 */
	private BoundingBox selectedPathsBox() {
		if (selectedPathsBox == null) {
			final Collection<Path> paths = backend.selectedPaths();
			if (paths != null && !paths.isEmpty()) selectedPathsBox = new Tree(new ArrayList<>(paths)).getBoundingBox();
		}
		return selectedPathsBox;
	}

	private void assembleDialog() {
		final JPanel buttonsPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 3, 3));
		buttonsPanel.add(cancelButton);
		buttonsPanel.add(okButton);

		setLayout(new GridBagLayout());
		final GridBagConstraints c = new GridBagConstraints();
		c.insets = new Insets(4, 10, 4, 10);
		c.gridx = 0;
		c.gridy = 0;
		c.anchor = GridBagConstraints.LINE_START;
		c.fill = GridBagConstraints.HORIZONTAL;
		c.weightx = 1;

		if (levelCombo.getItemCount() > 1) {
			add(section("Resolution Level", levelCombo, null), c);
			c.gridy++;
		}
		final JPanel sizeRow = new JPanel(new BorderLayout(4, 0));
		sizeRow.add(sizeCombo, BorderLayout.CENTER);
		sizeRow.add(pickButton, BorderLayout.EAST);
		add(section("Bounding Box Dimensions", sizeRow, sizeFields), c);
		c.gridy++;
		add(section("Bounding Box Center", centerCombo, centerFields), c);
		c.gridy++;
		if (!backend.isStandalone()) {
			add(section("Padding", null, paddingFields), c);
			c.gridy++;
		}
		add(section("Scope", scopeCombo, null), c);
		c.gridy++;
		final JPanel optionsPanel = new JPanel(new BorderLayout());
		optionsPanel.add(fastMaterializationCheckBox, BorderLayout.CENTER);
		final JButton helpButton = GuiUtils.Buttons.help(null);
		helpButton.setToolTipText("About single- vs multichannel crops");
		helpButton.addActionListener(e -> new GuiUtils(this).showHTMLDialog(getHelpMsg(),
				"Materialize Region... Help", true));
		optionsPanel.add(helpButton, BorderLayout.EAST);
		add(optionsPanel, c);
		c.gridy++;
		c.insets.top = 10;
		add(statusLabel, c);
		c.gridy++;
		c.insets.top = 14;
		add(buttonsPanel, c);
	}

	private String getHelpMsg() {
		if (backend.isStandalone()) {
			return "<HTML><div WIDTH=500><p>The region is read at full resolution into memory as a new image. "
					+ "Select the region with Select in viewer, or define its dimensions and center "
					+ "numerically. With several sources, all of them can be read as the channels of a single "
					+ "image: they are assumed to share the same voxel grid.</p>"
					+ "<p>The Resolution Level sets which level of the pyramid is read (0 is full resolution). "
					+ "Dimensions are then in pixels of that level, and the level is recorded in the image. Full "
					+ "volume reads the whole level: raise the level until it fits in memory.</p>";
		}
		return "<HTML><div WIDTH=500><p>"
				+ "Only the channel (and time point) currently being traced is materialized. To crop <i>all</i> "
				+ "channels of the same region into a multichannel image, run the <i>Big Data &gt; Materialize "
				+ "Multichannel Region</i> template script.</p>"
				+ "<ul>"
				+ "<li>Pixel edits are local to the crop: only path geometry persists, nothing is written back to the "
				+ "streamed source.</li>"
				+ "<li>While a crop is open, tracing operations on the crop and commands that read the image data (e.g., "
				+ "GWDT tracing) are restricted to the crop's bounds. Tracing in BDV/BVV still searches the full "
				+ "volume. Close the crop's image window to restore the full volume for those commands.</li>"
				+ "<li>Select in viewer (BDV and BVV) sets the dimensions and center from a box drawn on the "
				+ "data, and resets padding to 0. The box can be dragged by its corners or adjusted via the"
				+ "sliders. Use it to materialize regions that have no paths.</li>"
				+ "<li>Auto-bounds uses the bounding box of all paths or of the selected paths (as chosen) and "
				+ "ignores the Bounding Box Center. Padding is added on top.</li>"
				+ "</ul>";
	}

	private JPanel section(final String title, final JComponent combo, final XYZFieldsPanel fields) {
		final JPanel panel = new JPanel(new BorderLayout(0, 4));
		if (combo != null) panel.add(combo, BorderLayout.NORTH);
		if (fields != null) panel.add(fields, BorderLayout.CENTER);
		return GuiUtils.Panels.section(title, panel);
	}

	private boolean isPathInProgress() {
		return backend.isPathInProgress();
	}

	// Runs while this dialog is hidden. The nested event loop keeps the EDT responsive until the selector
	// reports back, which is what the modal wait did until now
	private void pickRegionWhileHidden() {
		final RegionSelector selector = RegionSelector.of(backend.viewer());
		if (selector == null) return;
		final BoundingBox current = resolveBoundingBox(new StringBuilder()); // null is fine: view-based default
		final SecondaryLoop loop = Toolkit.getDefaultToolkit().getSystemEventQueue().createSecondaryLoop();
		final BoundingBox[] picked = new BoundingBox[1];
		final boolean[] done = { false };
		try {
			selector.select(current, box -> {
				picked[0] = box;
				done[0] = true;
				loop.exit();
			});
			if (!done[0]) loop.enter(); // a selector may report back before returning
		} catch (final RuntimeException ex) {
			SNTUtils.error("Region selection failed", ex);
			picked[0] = null;
		}
		if (picked[0] != null) applyPickedRegion(picked[0]);
	}

	private void applyPickedRegion(final BoundingBox box) {
		final Calibration cal = backend.calibration(level());
		final PointInImage o = box.origin();
		final PointInImage e = box.originOpposite();
		updatingEstimate = true; // one estimate once all fields are set, see updateEstimate()
		try {
			sizeCombo.setSelectedItem(SIZE_OTHER);
			centerCombo.setSelectedItem(CENTER_OTHER);
			sizeFields.setValue(0, Math.abs(e.x - o.x) / cal.pixelWidth);
			sizeFields.setValue(1, Math.abs(e.y - o.y) / cal.pixelHeight);
			sizeFields.setValue(2, Math.abs(e.z - o.z) / cal.pixelDepth);
			centerFields.setValue(0, (o.x + e.x) / 2);
			centerFields.setValue(1, (o.y + e.y) / 2);
			centerFields.setValue(2, (o.z + e.z) / 2);
			for (int i = 0; i < 3; i++)
				paddingFields.setValue(i, 0);
		} finally {
			updatingEstimate = false;
		}
		updateEstimate();
	}

	/** @return the selected resolution level (0 is full resolution) */
	private int level() {
		return Math.max(0, levelCombo.getSelectedIndex());
	}

	// The levels available depend on the scope: with several sources, only those that all of them share
	private void populateLevels() {
		final int previous = level();
		final int n = backend.numLevels((String) scopeCombo.getSelectedItem());
		updatingLevels = true;
		try {
			levelCombo.removeAllItems();
			for (int l = 0; l < n; l++) {
				levelCombo.addItem(ViewerMaterializer.levelLabel(l, backend.downsampling(l)));
			}
			levelCombo.setSelectedIndex(Math.min(previous, n - 1));
		} finally {
			updatingLevels = false;
		}
		currentLevel = level();
	}

	private void levelChoiceChanged() {
		if (updatingLevels) return;
		final int newLevel = level();
		if (newLevel == currentLevel) return;
		// A region defined in pixels (e.g., picked in the viewer) keeps its extent in world units. Presets
		// are not rescaled: they are, by definition, a number of pixels
		if (SIZE_OTHER.equals(sizeCombo.getSelectedItem())) {
			final double[] oldF = backend.downsampling(currentLevel);
			final double[] newF = backend.downsampling(newLevel);
			updatingEstimate = true; // one estimate once all fields are set, see updateEstimate()
			try {
				for (int d = 0; d < 3; d++)
					sizeFields.setValue(d, Math.max(1, Math.round(sizeFields.getValue(d, 0) * oldF[d] / newF[d])));
			} finally {
				updatingEstimate = false;
			}
		}
		currentLevel = newLevel;
		updateEstimate();
	}

	private void sizeChoiceChanged() {
		final String choice = (String) sizeCombo.getSelectedItem();
		final boolean isOther = SIZE_OTHER.equals(choice);
		sizeFields.setFieldsEnabled(isOther);
		final int[] preset = SIZE_PRESETS.get(choice);
		if (preset != null) {
			sizeFields.setValue(0, preset[0]);
			sizeFields.setValue(1, preset[1]);
			sizeFields.setValue(2, preset[2]);
		}
		final boolean autoBounds = SIZE_AUTO_ALL.equals(choice) || SIZE_AUTO_SELECTED.equals(choice);
		centerCombo.setEnabled(!autoBounds && !SIZE_FULL.equals(choice));
		// setSelectedItem(...) only fires centerCombo's own listener (which itself calls
		// centerChoiceChanged()) if the selection actually changes; call it explicitly only in the
		// cases where that won't happen, so a single choice change never triggers two
		// updateEstimate() passes (each a full bounding-box resolution)
		if (autoBounds && !CENTER_AUTO.equals(centerCombo.getSelectedItem())) {
			centerCombo.setSelectedItem(CENTER_AUTO);
		} else {
			centerChoiceChanged();
		}
	}

	private void centerChoiceChanged() {
		final String choice = (String) centerCombo.getSelectedItem();
		centerFields.setFieldsEnabled(centerCombo.isEnabled() && CENTER_OTHER.equals(choice));
		updateEstimate();
	}

	private void updateEstimate() {
		if (updatingEstimate) return; // see field Javadoc: setValue(...) below re-fires this listener
		updatingEstimate = true;
		try {
			final StringBuilder error = new StringBuilder();
			final BoundingBox box = resolveBoundingBox(error);
			if (box == null) {
				setStatus(error.toString(), GuiUtils.Notices.PendingNotice.ERROR);
				okButton.setEnabled(false);
				return;
			}
			// Resolve against the loaded source's own bounds (not just the requested region) so the
			// estimate always reflects what will actually be produced: a region that partially exceeds
			// the source is silently trimmed by materializeDisplayCanvas() itself (independently per
			// axis/side), and one that misses the source entirely is rejected outright. Without this,
			// the dialog could show/allow a region that either overstates the real result (partial
			// overlap - the estimate here would show the full requested size, not the smaller actual
			// one) or fails only after the user commits (no overlap at all)
			final Calibration cal = backend.calibration(level());
			final SNT.VoxelBounds voxelBounds;
			try {
				voxelBounds = backend.resolveVoxelBounds(box, cal, (String) scopeCombo.getSelectedItem(), level());
			} catch (final IllegalStateException | IllegalArgumentException ex) {
				setStatus(ex.getMessage(), GuiUtils.Notices.PendingNotice.ERROR);
				okButton.setEnabled(false);
				return;
			}
			final long width = voxelBounds.max()[0] - voxelBounds.min()[0] + 1;
			final long height = voxelBounds.max()[1] - voxelBounds.min()[1] + 1;
			final long depth = voxelBounds.max()[2] - voxelBounds.min()[2] + 1;
			// Reflect the resolved size back into sizeFields ONLY for the Auto-bounds choices, where
			// sizeFields is a pure read-only preview never consulted by resolveBoundingBox(). For
			// Preset/Other, sizeFields is resolveBoundingBox()'s own INPUT (the pre-padding size)
			// "dims" here already has padding baked in (box.expand(...) was applied above), so writing
			// it back would feed the padded size into the next pass as if it were the new input,
			// adding padding again on top of padding, forever!!
			final String sizeChoice = (String) sizeCombo.getSelectedItem();
			final boolean autoBoundsSize = SIZE_AUTO_ALL.equals(sizeChoice) || SIZE_AUTO_SELECTED.equals(sizeChoice)
					|| SIZE_FULL.equals(sizeChoice);
			if (autoBoundsSize) {
				sizeFields.setValue(0, width);
				sizeFields.setValue(1, height);
				sizeFields.setValue(2, depth);
			}
			if (!(centerCombo.isEnabled() && CENTER_OTHER.equals(centerCombo.getSelectedItem()))) {
				final SNTPoint centroid = box.getCentroid();
				centerFields.setValue(0, centroid.getX());
				centerFields.setValue(1, centroid.getY());
				centerFields.setValue(2, centroid.getZ());
			}
			final long bytesNeeded = backend.estimateBytes(width, height, depth, (String) scopeCombo.getSelectedItem());
			estimatedBytes = bytesNeeded;
			final long bytesAvailable = backend.memoryBudget();
			// Neither condition below is an error, both describe a valid, resolvable crop the user may still genuinely
			// want - so they only ever affect the message/color, never okButton.
			// voxelBounds.clamped(): the requested region (size/center/padding combined) reaches past
			// the loaded source on at least one side; the numbers above are already the real, trimmed
			// result, not the requested one, but the user should still know their request didn't fully
			// fit. Small XY: e.g. a single-node selection with no padding resolves to a valid but 1-2 px
			// cube - technically correct but unlikely to provide useful editing context. Z is deliberately not checked
			final List<String> notes = new ArrayList<>();
			// The box of the full volume coincides with the edge of the data by definition
			if (voxelBounds.clamped() && !SIZE_FULL.equals(sizeChoice)) notes.add("reached the loaded data's edge");
			if (width < MIN_USEFUL_XY_PX || height < MIN_USEFUL_XY_PX) {
				notes.add("XY smaller than " + MIN_USEFUL_XY_PX + " px; may be too small for useful editing context");
			}
			final String dimsMsg = String.format("Estimated crop: %dx%dx%d px%s%s", width, height, depth,
					(level() > 0) ? " at level " + level() : "",
					notes.isEmpty() ? "" : " (" + String.join("; ", notes) + ")");
			final int type = notes.isEmpty() ? -1 : GuiUtils.Notices.PendingNotice.INFO;
			if (bytesNeeded < 0) {
				setStatus(dimsMsg + " (RAM estimate unavailable)", type);
				okButton.setEnabled(true);
			} else if (bytesNeeded > bytesAvailable) {
				setStatus(String.format("%s, ~%.2f GB: exceeds the %.2f GB available. Reduce size/padding.",
						dimsMsg, bytesNeeded / 1e9, bytesAvailable / 1e9), GuiUtils.Notices.PendingNotice.ERROR);
				okButton.setEnabled(false);
			} else {
				setStatus(String.format("%s, ~%.2f GB. Pixel data will be copied into memory.", dimsMsg,
						bytesNeeded / 1e9), type);
				okButton.setEnabled(true);
			}
		} finally {
			updatingEstimate = false;
		}
	}

	private void setStatus(final String text, final int pendingNoticeType) {
		switch (pendingNoticeType) {
			case GuiUtils.Notices.PendingNotice.ERROR ->
					statusLabel.setIcon(new com.formdev.flatlaf.icons.FlatOptionPaneErrorIcon());
			case GuiUtils.Notices.PendingNotice.INFO ->
					statusLabel.setIcon(new com.formdev.flatlaf.icons.FlatOptionPaneInformationIcon());
			case GuiUtils.Notices.PendingNotice.WARN ->
					statusLabel.setIcon(new com.formdev.flatlaf.icons.FlatOptionPaneWarningIcon());
			default -> statusLabel.setIcon(null);
		}
		statusLabel.setText(GuiUtils.getWrappedText(statusLabel, text, getStatusLabelMaxWidth()));
	}

	private int getStatusLabelMaxWidth() {
		// getWidth() is 0 before the first pack()/show, e.g. when sizeChoiceChanged() triggers the initial
		// updateEstimate() call in the constructor. There the getWidth() - 16 fallback yields a near-zero/negative
		// width, which forces the wrapped HTML into a tall, one-word-per-line block and inflates pack()'s result;
		// the later componentResized() fix then shrinks the label but not the already packed dialog, leaving blank
		// space above/below. STATUS_LABEL_MAX_WIDTH is a sane placeholder
		int maxWidth = (getWidth() > 0) ? getWidth() - 16 : STATUS_LABEL_MAX_WIDTH;
		if (statusLabel.getIcon() != null)
			maxWidth -= statusLabel.getIcon().getIconWidth();
		return maxWidth;
	}

	/**
	 * Resolves the current dialog configuration into a single {@link BoundingBox}, in world/calibrated
	 * units, ready for {@link SNT#materializeDisplayCanvas(BoundingBox)}. Used by both the live status
	 * estimate and the OK button, so they can never disagree.
	 *
	 * @param errorOut populated with a user-facing message if resolution fails
	 * @return the resolved box, or {@code null} if the current configuration is invalid
	 */
	private BoundingBox resolveBoundingBox(final StringBuilder errorOut) {
		final Calibration cal = backend.calibration(level());
		final String sizeChoice = (String) sizeCombo.getSelectedItem();
		final BoundingBox box;
		if (SIZE_FULL.equals(sizeChoice)) {
			final BoundingBox volume = backend.volumeBox();
			if (volume == null) {
				errorOut.append("The extent of the volume is not available.");
				return null;
			}
			box = volume.clone();
			box.setSpacing(cal.pixelWidth, cal.pixelHeight, cal.pixelDepth, cal.getUnit());
		} else if (SIZE_AUTO_ALL.equals(sizeChoice) || SIZE_AUTO_SELECTED.equals(sizeChoice)) {
			final boolean fromSelection = SIZE_AUTO_SELECTED.equals(sizeChoice);
			final BoundingBox cached = fromSelection ? selectedPathsBox() : allPathsBox();
			if (cached == null) {
				errorOut.append(fromSelection ? "No paths are currently selected."
						: "No paths exist to compute a bounding box from.");
				return null;
			}
			box = cached.clone(); // never mutate the cache: setSpacing()/expand() below are in-place
			box.setSpacing(cal.pixelWidth, cal.pixelHeight, cal.pixelDepth, cal.getUnit());
		} else {
			final double sizeXPx = sizeFields.getValue(0, 0);
			final double sizeYPx = sizeFields.getValue(1, 0);
			final double sizeZPx = sizeFields.getValue(2, 0);
			if (sizeXPx <= 0 || sizeYPx <= 0 || sizeZPx <= 0) {
				errorOut.append("Size must be a positive number of pixels along each axis.");
				return null;
			}
			final SNTPoint center = resolveCenter(errorOut);
			if (center == null) return null;
			final double halfWidth = sizeXPx * cal.pixelWidth / 2;
			final double halfHeight = sizeYPx * cal.pixelHeight / 2;
			final double halfDepth = sizeZPx * cal.pixelDepth / 2;
			box = new BoundingBox();
			box.setSpacing(cal.pixelWidth, cal.pixelHeight, cal.pixelDepth, cal.getUnit());
			box.setOrigin(new PointInImage(center.getX() - halfWidth, center.getY() - halfHeight,
					center.getZ() - halfDepth));
			box.setOriginOpposite(new PointInImage(center.getX() + halfWidth, center.getY() + halfHeight,
					center.getZ() + halfDepth));
		}
		final double padX = paddingFields.getValue(0, 0);
		final double padY = paddingFields.getValue(1, 0);
		final double padZ = paddingFields.getValue(2, 0);
		if (padX < 0 || padY < 0 || padZ < 0) {
			errorOut.append("Padding must be a non-negative number.");
			return null;
		}
		box.expand(padX, padY, padZ);
		return box;
	}

	/**
	 * @return the center to use for a fixed-size (Preset/Other) region, in world/calibrated units, or
	 *         {@code null} if it cannot be resolved (error message appended to {@code errorOut})
	 */
	private SNTPoint resolveCenter(final StringBuilder errorOut) {
		final String choice = (String) centerCombo.getSelectedItem();
		if (CENTER_OTHER.equals(choice)) {
			return new PointInImage(centerFields.getValue(0, 0), centerFields.getValue(1, 0),
					centerFields.getValue(2, 0));
		}
		if (CENTER_SCENE.equals(choice)) {
			final AbstractBigViewer viewer = backend.viewer();
			final SNTPoint center = (viewer != null && viewer.isOpen()) ? viewer.getSceneCenter() : null;
			if (center != null) return center;
			// No viewer open (or its viewport isn't realized yet): fall through to the same
			// path-centroid fallback used by CENTER_AUTO
		}
		// CENTER_AUTO, and CENTER_SCENE's fallback above, resolve to the centroid of the selected
		// paths if any are selected, else every loaded path, mirroring materializeDisplayCanvas()'s
		// own selected-else-all fallback. Uses the same memoized boxes as the size section, so this
		// never re-traverses paths
		final BoundingBox box = selectedPathsBox() != null ? selectedPathsBox() : allPathsBox();
		if (box == null) {
			errorOut.append(backend.isStandalone() ? "The viewer is not ready: its center is not available."
					: "No paths exist to center the region on.");
			return null;
		}
		return box.getCentroid();
	}

	private void loadPrefs() {
		paddingFields.setValue(0, backend.isStandalone() ? 0 : Double.parseDouble(backend.get("mrd.xpad", "10")));
		paddingFields.setValue(1, backend.isStandalone() ? 0 : Double.parseDouble(backend.get("mrd.ypad", "10")));
		paddingFields.setValue(2, backend.isStandalone() ? 0 : Double.parseDouble(backend.get("mrd.zpad", "10")));
		fastMaterializationCheckBox.setSelected(backend.isFast());
	}

	// Done after the item removal in the constructor and before the listeners are attached: unknown items are
	// ignored by setSelectedItem(), and sizeChoiceChanged() syncs the dependent state
	private void restoreChoices() {
		sizeCombo.setSelectedItem(backend.get(PREF_SIZE_CHOICE, backend.isStandalone() ? SIZE_OTHER : SIZE_AUTO_ALL));
		if (SIZE_OTHER.equals(sizeCombo.getSelectedItem())) {
			sizeFields.setValue(0, Double.parseDouble(backend.get(PREF_SIZE_X, "512")));
			sizeFields.setValue(1, Double.parseDouble(backend.get(PREF_SIZE_Y, "512")));
			sizeFields.setValue(2, Double.parseDouble(backend.get(PREF_SIZE_Z, "256")));
		}
		// Center coordinates are dataset specific: only the Auto/Scene choices are restored
		final String center = backend.get(PREF_CENTER_CHOICE, backend.isStandalone() ? CENTER_SCENE : CENTER_AUTO);
		if (!CENTER_OTHER.equals(center)) centerCombo.setSelectedItem(center);
		// Secondary layer may not be available next time: setSelectedItem() ignores it then
		scopeCombo.setSelectedItem(backend.getTemp(PREF_SCOPE_CHOICE, SCOPE_MAIN));
	}

	private void savePrefs() {
		backend.set("mrd.xpad", "" + paddingFields.getValue(0, 10));
		backend.set("mrd.ypad", "" + paddingFields.getValue(1, 10));
		backend.set("mrd.zpad", "" + paddingFields.getValue(2, 10));
		backend.setFast(fastMaterializationCheckBox.isSelected());
		// Not remembered: the volume may not fit in memory at the level that is selected next time
		if (!SIZE_FULL.equals(sizeCombo.getSelectedItem()))
			backend.set(PREF_SIZE_CHOICE, (String) sizeCombo.getSelectedItem());
		if (SIZE_OTHER.equals(sizeCombo.getSelectedItem())) {
			backend.set(PREF_SIZE_X, "" + sizeFields.getValue(0, 512));
			backend.set(PREF_SIZE_Y, "" + sizeFields.getValue(1, 512));
			backend.set(PREF_SIZE_Z, "" + sizeFields.getValue(2, 256));
		}
		// Auto-bounds forces the center to Auto: do not overwrite the user's own choice
		if (centerCombo.isEnabled()) backend.set(PREF_CENTER_CHOICE, (String) centerCombo.getSelectedItem());
		backend.setTemp(PREF_SCOPE_CHOICE, (String) scopeCombo.getSelectedItem());
	}

	/**
	 * @return {@code true} if the user confirmed the dialog (clicked "Materialize" with a valid
	 *         configuration), {@code false} if canceled/dismissed
	 */
	public boolean succeeded() {
		return succeeded;
	}

	/**
	 * @return the resolved region, in world/calibrated units, ready for
	 *         {@link SNT#materializeDisplayCanvas(BoundingBox)}. Only valid if {@link #succeeded()}.
	 */
	public BoundingBox getResolvedBoundingBox() {
		return resolvedBox;
	}

	/**
	 * @return true if "Scope" is set to the secondary (filtered) image, false for the main streamed
	 *         source (the default, and the only option when no secondary image is loaded).
	 */
	public boolean isSecondaryLayerScope() {
		return SCOPE_SECONDARY.equals(scopeCombo.getSelectedItem());
	}

	/**
	 * @return true if "Scope" is set to all sources of a viewer that is not linked to an SNT session, i.e., all of
	 *         them are to be read as the channels of a single image
	 */
	public boolean isAllSourcesScope() {
		return SCOPE_ALL_SOURCES.equals(scopeCombo.getSelectedItem());
	}

	/**
	 * @return the resolution level to read the region from (0 is full resolution). Only valid if
	 *         {@link #succeeded()}
	 */
	public int getLevel() {
		return level();
	}

	/** @return whether "Fast materialization" is selected */
	public boolean isFastMaterialization() {
		return fastMaterializationCheckBox.isSelected();
	}

	/**
	 * @return the estimated size, in bytes, of the region returned by {@link #getResolvedBoundingBox()}
	 *         - i.e. exactly what {@link SNT#estimateMaterializationBytes(long, long, long)} reported
	 *         for it the moment "Materialize" was pressed - or -1 if unavailable. Only valid if
	 *         {@link #succeeded()}. Callers wanting to warn about a long-running materialization
	 *         should use this rather than recomputing the estimate themselves.
	 */
	public long getEstimatedBytes() {
		return estimatedBytes;
	}

	// Everything this dialog needs from the context it is shown in: an SNT session or a viewer without one
	private interface Backend {
		boolean isStandalone();

		Window owner();

		/** @return the viewer the region is selected in. May be null */
		AbstractBigViewer viewer();

		List<String> scopes();

		String unit();

		Calibration calibration();

		/** @return the calibration of a resolution level (0 is full resolution) */
		Calibration calibration(int level);

		/** @return the number of resolution levels available for a scope */
		int numLevels(String scope);

		/** @return the extent of the volume in world (calibrated) units, or null if unknown or not applicable */
		BoundingBox volumeBox();

		/** @return how much coarser a level is than full resolution, along each axis (x, y, z) */
		double[] downsampling(int level);

		boolean isPathInProgress();

		Collection<Path> allPaths();

		Collection<Path> selectedPaths();

		SNT.VoxelBounds resolveVoxelBounds(BoundingBox box, Calibration cal, String scope, int level);

		long estimateBytes(long width, long height, long depth, String scope);

		long memoryBudget();

		String get(String key, String defaultValue);

		void set(String key, String value);

		String getTemp(String key, String defaultValue);

		void setTemp(String key, String value);

		boolean isFast();

		void setFast(boolean fast);
	}

	private record SntBackend(SNTUI ui, SNT plugin) implements Backend {

		@Override
			public boolean isStandalone() {
				return false;
			}

			@Override
			public Window owner() {
				return ui;
			}

			@Override
			public AbstractBigViewer viewer() {
				return ui.getActiveBigViewer();
			}

			@Override
			public List<String> scopes() {
				final List<String> items = new ArrayList<>(List.of(SCOPE_MAIN));
				if (plugin.isSecondaryDataAvailable()) items.add(SCOPE_SECONDARY);
				return items;
			}

			@Override
			public String unit() {
				return plugin.getSpacingUnits();
			}

			@Override
			public Calibration calibration() {
				return plugin.getCalibration();
			}

			@Override
			public Calibration calibration(final int level) {
				return plugin.getCalibration();
			}

			@Override
			public int numLevels(final String scope) {
				return 1;
			}

			@Override
			public BoundingBox volumeBox() {
				return null;
			}

			@Override
			public double[] downsampling(final int level) {
				return new double[] { 1, 1, 1 };
			}

			@Override
			public boolean isPathInProgress() {
				final AbstractBigViewer viewer = viewer();
				return plugin.isPathInProgress() || (viewer != null && viewer.isPathInProgress());
			}

			@Override
			public Collection<Path> allPaths() {
				return plugin.getPathAndFillManager().getPaths();
			}

			@Override
			public Collection<Path> selectedPaths() {
				return plugin.getPathAndFillManager().getSelectedPaths();
			}

			@Override
			public SNT.VoxelBounds resolveVoxelBounds(final BoundingBox box, final Calibration cal, final String scope,
					final int level) {
				return plugin.resolveVoxelBounds(box, cal, SCOPE_SECONDARY.equals(scope));
			}

			@Override
			public long estimateBytes(final long width, final long height, final long depth, final String scope) {
				return plugin.estimateMaterializationBytes(width, height, depth);
			}

			@Override
			public long memoryBudget() {
				return plugin.getMaterializationMemoryBudget();
			}

			@Override
			public String get(final String key, final String defaultValue) {
				return ui.getPrefs().get(key, defaultValue);
			}

			@Override
			public void set(final String key, final String value) {
				ui.getPrefs().set(key, value);
			}

			@Override
			public String getTemp(final String key, final String defaultValue) {
				return ui.getPrefs().getTemp(key, defaultValue);
			}

			@Override
			public void setTemp(final String key, final String value) {
				ui.getPrefs().setTemp(key, value);
			}

			@Override
			public boolean isFast() {
				return ui.getPrefs().isFastCropMaterializationEnabled();
			}

			@Override
			public void setFast(final boolean fast) {
				ui.getPrefs().setFastCropMaterialization(fast);
			}
		}

	private record ViewerBackend(AbstractBigViewer viewer) implements Backend {
			// Not persisted: only for the remainder of the session
			private static final Map<String, String> TEMP = new HashMap<>();

		@Override
			public boolean isStandalone() {
				return true;
			}

			@Override
			public Window owner() {
				return viewer.getViewerFrame();
			}


		@Override
			public List<String> scopes() {
				final List<String> items = new ArrayList<>(List.of(SCOPE_CURRENT_SOURCE));
				if (ViewerMaterializer.sourceCount(viewer) > 1) items.add(SCOPE_ALL_SOURCES);
				return items;
			}

			@Override
			public String unit() {
				return calibration().getUnit();
			}

			@Override
			public Calibration calibration() {
				return ViewerMaterializer.calibration(viewer);
			}

			@Override
			public Calibration calibration(final int level) {
				return ViewerMaterializer.calibration(viewer, level);
			}

			@Override
			public int numLevels(final String scope) {
				return ViewerMaterializer.numLevels(viewer, SCOPE_ALL_SOURCES.equals(scope));
			}

			@Override
			public BoundingBox volumeBox() {
				return viewer.getBoundingBox();
			}

			@Override
			public double[] downsampling(final int level) {
				return viewer.getDownsamplingFactors(-1, level);
			}

			@Override
			public boolean isPathInProgress() {
				return viewer.isPathInProgress();
			}

			@Override
			public Collection<Path> allPaths() {
				return List.of();
			}

			@Override
			public Collection<Path> selectedPaths() {
				return List.of();
			}

			@Override
			public SNT.VoxelBounds resolveVoxelBounds(final BoundingBox box, final Calibration cal, final String scope,
					final int level) {
				return ViewerMaterializer.resolveVoxelBounds(viewer, box, SCOPE_ALL_SOURCES.equals(scope), level);
			}

			@Override
			public long estimateBytes(final long width, final long height, final long depth, final String scope) {
				return ViewerMaterializer.estimateBytes(viewer, width, height, depth, SCOPE_ALL_SOURCES.equals(scope));
			}

			@Override
			public long memoryBudget() {
				return ViewerMaterializer.memoryBudget();
			}

			@Override
			public String get(final String key, final String defaultValue) {
				return SNTPrefs.get(MaterializeRegionDialog.class, key, defaultValue);
			}

			@Override
			public void set(final String key, final String value) {
				SNTPrefs.put(MaterializeRegionDialog.class, key, value);
			}

			@Override
			public String getTemp(final String key, final String defaultValue) {
				return TEMP.getOrDefault(key, defaultValue);
			}

			@Override
			public void setTemp(final String key, final String value) {
				TEMP.put(key, value);
			}

			@Override
			public boolean isFast() {
				return SNTPrefs.getBoolean(MaterializeRegionDialog.class, "fast", true);
			}

			@Override
			public void setFast(final boolean fast) {
				SNTPrefs.put(MaterializeRegionDialog.class, "fast", fast);
			}
		}
}
