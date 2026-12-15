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

import com.formdev.flatlaf.icons.FlatOptionPaneWarningIcon;
import sc.fiji.snt.SNTPrefs;
import sc.fiji.snt.SNTUI;
import sc.fiji.snt.SNTUtils;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.*;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;

/**
 * Implements a dialog for importing SWC files.
 */
public class SWCImportDialog extends JDialog {

	private boolean succeeded;

	private final FilePicker filePicker;
	private final PreviewArea previewArea;
	private final XYZFieldsPanel offsetPanel;
	private final XYZFieldsPanel scalingPanel;
	private final JButton okButton;
	private final JButton cancelButton;
	private final JCheckBox replaceExistingPathsCheckbox;
	private boolean assumePixelCoordinates;
	private boolean replaceExistingPaths;
	private File lastPreviewedFile;
	private final boolean usingSessionOffset;
	private final boolean showReplaceOption;

	public SWCImportDialog(final SNTUI ui, final File suggestedFile) {
		this(ui, suggestedFile, null);
	}

	/**
	 * @param ui                the parent UI
	 * @param suggestedFile     the file to pre-select in the file picker, or {@code null}
	 * @param worldOriginOffset the current session's {@code SNT#getWorldOriginOffset() world-origin offset}, or
	 *                          {@code null}/all-zero if none. When non-zero, the "Apply offset" fields are pre-filled
	 *                          with it (and the panel is expanded by default)
	 */
	public SWCImportDialog(final SNTUI ui, final File suggestedFile, final double[] worldOriginOffset) {
		this(ui, ui.getPrefs(), suggestedFile, worldOriginOffset, true);
	}

	/**
	 * Creates a dialog independent of SNT's UI, e.g., for the Bvv/Bdv viewers. Settings are not remembered and the
	 * option to replace existing paths is not offered
	 *
	 * @param owner             the parent window, or {@code null}
	 * @param suggestedFile     the file to pre-select in the file picker, or {@code null}
	 * @param worldOriginOffset the offset to pre-fill the "Apply offset" fields with, or {@code null}
	 */
	public SWCImportDialog(final Window owner, final File suggestedFile, final double[] worldOriginOffset) {
		this(owner, null, suggestedFile, worldOriginOffset, false);
	}

	private SWCImportDialog(final Window owner, final SNTPrefs prefs, final File suggestedFile,
							final double[] worldOriginOffset, final boolean replaceOption) {

		super(owner, "Import SWC...", Dialog.ModalityType.APPLICATION_MODAL);
		usingSessionOffset = worldOriginOffset != null
				&& (worldOriginOffset[0] != 0 || worldOriginOffset[1] != 0 || worldOriginOffset[2] != 0);
		loadFieldPrefs(prefs);
		showReplaceOption = replaceOption;
		replaceExistingPathsCheckbox = new JCheckBox("Replace existing paths?", replaceExistingPaths);
		replaceExistingPathsCheckbox
				.addItemListener(e -> replaceExistingPaths = replaceExistingPathsCheckbox.isSelected());
		offsetPanel = new XYZFieldsPanel("X axis ", "Y axis", "Z axis");
		scalingPanel = new XYZFieldsPanel("X axis", "Y axis", "Z axis", "Radius");
		loadBoxPanelPrefs(prefs, worldOriginOffset);
		previewArea = new PreviewArea();
		filePicker = new FilePicker(FilePicker.OPEN_DIALOG,
				(suggestedFile == null) ? getLastLoadedFile(prefs) : suggestedFile, "swc", "eswc");
		filePicker.addListener(previewArea);

		okButton = new JButton("Import");
		okButton.addActionListener( e-> {
			if (filePicker.invalidFileChoiceError())
				return;
			succeeded = true;
			if (prefs != null) savePrefs(prefs);
			dispose();
		});
		cancelButton = new JButton("Cancel");
		cancelButton.addActionListener( e-> {
			succeeded = false;
			dispose();
		});
		assembleDialog();
		setLocationRelativeTo(owner);
		setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
		pack();
		setVisible(true);
	}

	private void assembleDialog() {
		final JPanel buttonsPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 3, 3));
		buttonsPanel.add(okButton);
		buttonsPanel.add(cancelButton);

		setLayout(new GridBagLayout());
		final GridBagConstraints c = new GridBagConstraints();
		c.insets = new Insets(10, 10, 10, 10);
		c.gridx = 0;
		c.gridy = 0;
		c.anchor = GridBagConstraints.LINE_START;
		c.fill = GridBagConstraints.BOTH;
		c.weightx = 0;
		c.weighty = 0;
		c.insets.bottom += 20;
		add(filePicker, c);
		c.insets.bottom = 10;
		c.gridy++;
		if (showReplaceOption) {
			add(replaceExistingPathsCheckbox, c);
			c.gridy++;
		}
		add(ignoreCalibrationPanel(), c);
		c.gridy++;
		c.weighty = 1;
		add(previewArea.getCollapsiblePanel(), c);
		c.gridy++;
		c.weightx = 0;
		c.weighty = 0;
		add(new CollapsiblePanel("Apply offset" + (usingSessionOffset ? " (pre-filled from current session)" : ""),
				offsetPanel, !usingSessionOffset), c);
		c.gridy++;
		add(new CollapsiblePanel("Apply scaling factor", scalingPanel, true), c);
		c.gridy++;
		c.insets.top += 10;
		c.weightx = 1;
		add(buttonsPanel, c);
	}

	private void loadBoxPanelPrefs(final SNTPrefs prefs, final double[] worldOriginOffset) {
		if (usingSessionOffset) {
			offsetPanel.getField(0).setText(String.valueOf(worldOriginOffset[0]));
			offsetPanel.getField(1).setText(String.valueOf(worldOriginOffset[1]));
			offsetPanel.getField(2).setText(String.valueOf(worldOriginOffset[2]));
		} else {
			offsetPanel.getField(0).setText(pref(prefs, "swci.xoff", "0"));
			offsetPanel.getField(1).setText(pref(prefs, "swci.yoff", "0"));
			offsetPanel.getField(2).setText(pref(prefs, "swci.zoff", "0"));
		}
		scalingPanel.getField(0).setText(pref(prefs, "swci.xscl", "1"));
		scalingPanel.getField(1).setText(pref(prefs, "swci.yscl", "1"));
		scalingPanel.getField(2).setText(pref(prefs, "swci.zscl", "1"));
		scalingPanel.getField(3).setText(pref(prefs, "swci.rscl", "1"));
	}
	
	// Prefs are null if the dialog is not tied to SNT's UI
	private static String pref(final SNTPrefs prefs, final String key, final String defaultValue) {
		return (prefs == null) ? defaultValue : prefs.get(key, defaultValue);
	}

	private void loadFieldPrefs(final SNTPrefs prefs) {
		if (prefs == null) return;
		replaceExistingPaths = prefs.getBoolean("swci.replace", false);
		assumePixelCoordinates = prefs.getBoolean("swci.pixelcc", false);
	}

	private File getLastLoadedFile(final SNTPrefs prefs) {
		final String pref = pref(prefs, "swci.lastpath", "");
		return (pref.isEmpty()) ? new File(SNTPrefs.lastKnownDir(), "SNT.swc") : new File(pref);
	}

	private void savePrefs(final SNTPrefs prefs) {
		prefs.set("swci.replace",replaceExistingPaths);
		prefs.set("swci.pixelcc",assumePixelCoordinates);
		if (lastPreviewedFile != null)
			prefs.get("swci.lastfile", lastPreviewedFile.getAbsolutePath());
		final double[] offsets = getOffsets();
		prefs.set("swci.xoff", "" + offsets[0]);
		prefs.set("swci.yoff", "" + offsets[1]);
		prefs.set("swci.zoff", "" + offsets[2]);
		final double[] scalingFactors = getScalingFactors();
		prefs.set("swci.xscl", "" + scalingFactors[0]);
		prefs.set("swci.yscl", "" + scalingFactors[1]);
		prefs.set("swci.zscl", "" + scalingFactors[2]);
		prefs.set("swci.rscl", "" + scalingFactors[3]);
		prefs.set("swci.lastpath", getFile().getAbsolutePath());
	}

	private CollapsiblePanel ignoreCalibrationPanel() {
		final JLabel label = new JLabel("<HTML>This is not predicted by the SWC specification");
		label.setIcon(new FlatOptionPaneWarningIcon());
		class CCPanel extends CollapsiblePanel {

			CCPanel() {
				super("File uses pixel coordinates", label, !assumePixelCoordinates);
			}

			@Override
			public void setCollapsed(final boolean collapse) {
				super.setCollapsed(collapse);
				assumePixelCoordinates = !collapse;
			}

		}
		return new CCPanel();
	}

	public boolean succeeded() {
		return succeeded;
	}

	public File getFile() {
		return filePicker.getFile();
	}

	public double[] getOffsets() {
		return new double[] { offsetPanel.getValue(0, 0d), offsetPanel.getValue(1, 0d), offsetPanel.getValue(2, 0d) };
	}

	public double[] getScalingFactors() {
		return new double[] { scalingPanel.getValue(0, 1d), scalingPanel.getValue(1, 1d),
				scalingPanel.getValue(2, 1d), scalingPanel.getValue(3, 1d) };
	}

	public boolean isReplacePaths() {
		return replaceExistingPaths;
	}

	public boolean isAssumePixelCoordinates() {
		return assumePixelCoordinates;
	}

	private class PreviewArea extends JTextArea implements DocumentListener {

		PreviewArea() {
			super(10, 60);
			setFont(new Font(Font.MONOSPACED, Font.PLAIN, getFont().getSize()));
			setEditable(false);
		}

		void previewFileHeader(final File file) {
			if (isVisible() && lastPreviewedFile == file && getText().startsWith("#"))
				return;
			if (!sc.fiji.snt.util.IOUtils.isSWCFile(file)) {
				setForeground(GuiUtils.Colors.errorColor());
				setText("File path does not contain a valid SWC extension...");
				return;
			}
			try {
				setText("");
				setForeground(SWCImportDialog.this.getForeground());
				try (BufferedReader in = new BufferedReader(new FileReader(file))) {
					String line = in.readLine();
					while (line != null && line.startsWith("#")) {
						String  text = previewArea.getText();
						if (!text.isEmpty())
							text += "\n";
						setText(text + line);
						line = in.readLine();
					}
				}
				lastPreviewedFile = file;
				if (getText().isBlank())
					setText("File does not appear to have metadata header...");
				else
					setCaretPosition(0); // scroll to top
			} catch (final NullPointerException | IOException ex) {
				setForeground(GuiUtils.Colors.errorColor());
				if (SNTUtils.fileAvailable(file))
					setText(ex.getMessage());
				else
					setText("Path does not exist or cannot be read...");
			}
		}

		CollapsiblePanel getCollapsiblePanel() {
			class CPPlus extends CollapsiblePanel {

				public CPPlus(final String header, final Component contents, final boolean collapsedState) {
					super(header, contents, collapsedState);
				}

				@Override
				public void setCollapsed(final boolean collapse) {
					if (!collapse)
						previewFileHeader(filePicker.getFile());
					super.setCollapsed(collapse);
				}
			}
			return new CPPlus("Preview file header", new JScrollPane(this), true);
		}

		@Override
		public void changedUpdate(final DocumentEvent de) {
			previewFileHeader(filePicker.getFile());
		}

		@Override
		public void insertUpdate(final DocumentEvent de) {
			previewFileHeader(filePicker.getFile());
		}

		@Override
		public void removeUpdate(final DocumentEvent de) {
			previewFileHeader(filePicker.getFile());
		}
	}

}
