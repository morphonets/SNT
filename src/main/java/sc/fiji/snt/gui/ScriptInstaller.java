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

import org.scijava.Context;
import org.scijava.plugin.Parameter;
import org.scijava.script.ScriptInfo;
import org.scijava.script.ScriptLanguage;
import org.scijava.script.ScriptModule;
import org.scijava.script.ScriptService;
import org.scijava.ui.swing.script.TextEditor;
import org.scijava.util.FileUtils;
import sc.fiji.snt.SNTUI;
import sc.fiji.snt.SNTUtils;
import sc.fiji.snt.gui.IconFactory.GLYPH;

import javax.swing.*;
import java.awt.*;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.io.*;
import java.net.URL;
import java.util.List;
import java.util.*;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Utility class for discovery of SNT scripts
 * 
 * @author Tiago Ferreira
 */
public class ScriptInstaller {

	/** Matches requireVersion("x.y.z") calls (any quoted version string) in boilerplate scripts. */
	private static final Pattern REQUIRE_VERSION_PATTERN = Pattern
			.compile("(requireVersion\\(\\s*\")[^\"]*(\"\\s*\\))");

	@Parameter
	private Context context;

	@Parameter
	private ScriptService scriptService;

	/** Pattern to match demo scripts (case-insensitive) */
	public static final Pattern DEMO_SCRIPT = Pattern.compile(".*demo.*", Pattern.CASE_INSENSITIVE);
	/** Pattern to match non-demo scripts (case-insensitive) */
	public static final Pattern NON_DEMO_SCRIPT = Pattern.compile("^(?!.*demo).*$", Pattern.CASE_INSENSITIVE);

	private final SNTUI ui;
	private final GuiUtils guiUtils;
	private TreeSet<ScriptInfo> scripts;
	private static TextEditor editor;

	private Icon cmdFinderIcon;

	public ScriptInstaller(final Context context, final Component parent){
		context.inject(this);
		if (parent instanceof SNTUI)
			ui = (SNTUI)parent;
		else
			ui = null;
		guiUtils = new GuiUtils(parent);
		init();
	}

	private void init() {
		scripts = new TreeSet<>(Comparator.comparing(this::getScriptLabel));

		// 1. Include script_templates that are not discovered by ScriptService
		final Map<String, URL> map = FileUtils.findResources(null,
			"script_templates/Neuroanatomy", null);
		if (map != null) {
			map.forEach((k, v) -> {
				try {
					if (!k.toLowerCase().contains("boilerplate"))
						scripts.add(new ScriptInfo(context, v, k));
				}
				catch (final IOException ignored) {
					// just skip file
				}
			});
		}
		// 2. Parse discovered scripts
		addAllDiscoveredScripts();

		// 3. Include all other scripts
		addLocalScripts();

	}

	private void addLocalScripts() {
		// Do a second pass in case scripts outside the plugins directory are missing
		final File dir = getScriptsDir();
		if (dir == null) return;
		final File[] filteredScripts = dir.listFiles((file) -> {
			final ScriptLanguage lang = scriptService.getLanguageByExtension(FileUtils.getExtension(file));
			if (lang == null) return false;
			final String name = file.getName();
			return file.canRead() && (name.contains("SNT") || name.toLowerCase().contains("neuroanatomy"));
		});
		if (filteredScripts != null) {
			for (final File file : filteredScripts) {
				final ScriptInfo si = scriptService.getScript(file);
				if (si != null) {
					scripts.add(si);
				}
			}
		}
	}

	private String getScriptsDirPath() {
		File dir = getScriptsDir();
		return (dir==null) ? null : dir.getAbsolutePath();
	}

	public File getScriptsDir() {
		final List<File> dirs = scriptService.getScriptDirectories();
		for (final File dir : dirs) {
			if (!dir.getAbsolutePath().contains("plugins")) return dir;
		}
		return null;
	}

	private void addAllDiscoveredScripts() {
		for (int attempt = 0; attempt < 3; attempt++) {
			try {
				scripts.addAll(findSNTScripts());
				return;
			} catch (final ConcurrentModificationException ex) {
				// Script dirs can be modified by another thread (e.g., autostart macros running while Fiji is still
				// registering them and there has been reports of weirdness in ShortcutWindowCmd: we'll retry just in case
				SNTUtils.log("Script discovery retry " + (attempt + 1));
				try {
					Thread.sleep(100L * (attempt + 1));
				} catch (final InterruptedException ie) {
					Thread.currentThread().interrupt();
					return;
				}
			}
		}
	}

	private List<ScriptInfo> findSNTScripts() {
		final List<ScriptInfo> found = new ArrayList<>();
		for (final ScriptInfo si : scriptService.getScripts()) {
			final String path = si.getPath();
			if (path != null && (path.contains("SNT") || path.toLowerCase().contains("neuroanatomy")))
				found.add(si);
		}
		return found;
	}

	private void runScript(final ScriptInfo si) {
		if (ui != null) ui.showStatus("Running script...", false);
		final Future<ScriptModule> fsm = scriptService.run(si, true,
			(Map<String, Object>) null);
		if (fsm.isCancelled() && ui != null) {
			ui.showStatus("Script canceled...", true);
		}
		else if (fsm.isDone() && ui != null) {
			ui.showStatus("Script completed...", true);
		}
	}

	private TextEditor getTextEditor() {
		return getSharedEditor((context == null) ? SNTUtils.getContext() : context);
	}

	/**
	 * The Script Editor shared by all scripts opened from SNT. A closed editor is disposed of
	 * and cannot be shown again (and must not be kept in memory): a new one is created then
	 */
	private static synchronized TextEditor getSharedEditor(final Context ctx) {
		if (editor == null || !editor.isDisplayable()) {
			final TextEditor ed = new TextEditor(ctx);
			// do not keep a closed editor in memory
			ed.addWindowListener(new java.awt.event.WindowAdapter() {

				@Override
				public void windowClosed(final java.awt.event.WindowEvent e) {
					synchronized (ScriptInstaller.class) {
						if (editor == ed) editor = null;
					}
				}
			});
			editor = ed;
		}
		return editor;
	}

	private void openScript(final ScriptInfo si) {
		if (ui != null) ui.showStatus("Opening script...", false);
		final BufferedReader reader = si.getReader();
		if (reader == null) { // local file
			getTextEditor().open(new File(si.getPath()));
		}
		else { // jar file
			try {
				final StringBuilder stringBuffer = new StringBuilder();
				String line;
				while ((line = reader.readLine()) != null) {
					stringBuffer.append(line).append("\n");
				}
				getTextEditor().createNewDocument(getScriptLabel(si), stringBuffer.toString());
			}
			catch (final IOException e) {
				SNTUtils.error(e);
			}
		}
		getTextEditor().getTextArea().setCaretPosition(0); // scroll to top
		getTextEditor().setVisible(true);
		if (ui != null) ui.showStatus("", false);
	}

	private JMenu getMenu(final String folder, final Pattern excludePattern, final boolean trimExtension) {
		final JMenu sMenu = new JMenu((folder == null) ? "Full List" : folder.replace("_", " "));
		sMenu.setIcon(getIcon(sMenu.getText()));
		for (final ScriptInfo si : scripts) {
			final String[] dirAndFile = getDirAndFilename(si.getPath());
			if (dirAndFile == null || (folder != null && !dirAndFile[0].contains(folder))) continue;
			if (excludePattern != null && excludePattern.matcher(dirAndFile[1]).matches()) continue;
			sMenu.add(menuItem(si, trimExtension));
		}
		return sMenu;
	}

	private Icon getIcon(final String menuName) {
        return switch (menuName) {
            case "Analysis" -> IconFactory.menuIcon(GLYPH.CHART);
            case "Batch" -> IconFactory.menuIcon(GLYPH.COG);
			case "Big Data" -> IconFactory.menuIcon(GLYPH.DATABASE);
			case "Demos" -> IconFactory.menuIcon(GLYPH.GRADUATION_CAP);
            case "Full List" -> IconFactory.menuIcon(GLYPH.LIST);
            case "Misc" -> IconFactory.menuIcon(GLYPH.ELLIPSIS);
            case "Render" -> IconFactory.menuIcon(GLYPH.CUBE);
			case "Recipes" -> IconFactory.menuIcon(GLYPH.SCROLL);
			case "Skeletons and ROIs" -> IconFactory.menuIcon(GLYPH.BEZIER_CURVE);
			case "Spines and Varicosities" -> IconFactory.menuIcon('\ue29c', true);
			case "Tracing" -> IconFactory.menuIcon(GLYPH.ROUTE);
            case "Time-lapses" -> IconFactory.menuIcon(GLYPH.VIDEO);
            default -> null;
        };
	}
	private JMenuItem menuItem(final ScriptInfo si, final boolean trimExtension) {
		final IconActionableMenuItem mItem = new IconActionableMenuItem(getScriptLabel(si, trimExtension),
				IconFactory.menuIcon(GLYPH.EXTERNAL_LINK, IconFactory.secondaryColor()));
		mItem.setIconHoverIcon(IconFactory.menuIcon(GLYPH.OPEN_FOLDER));
		mItem.setToolTipText("Click to run script. Click the icon to open it");
		mItem.putClientProperty("cmdFinder-icon", getCmdFinderIcon());
		mItem.putClientProperty("cmdFinder-reveal", (Runnable) () -> openScript(si)); // Shift+Enter in palette
		mItem.putClientProperty("cmdFinder-script", true); // flags entry for SNTCommandFinder's '$' filter
		final String header = headerKeywords(si);
		final String lang = languageKeywords(si);
		mItem.putClientProperty("cmdFinder-keywords", (header == null) ? lang : header + "," + lang);
		mItem.addActionListener(e -> runScript(si));
		mItem.addIconActionListener(e -> openScript(si));
		return mItem;
	}

	private static final Pattern KEYWORDS_HEADER = Pattern.compile("^\\W*keywords:\\s*(.+?)\\s*$",
			Pattern.CASE_INSENSITIVE);

	/**
	 * Returns the comma-separated terms of the 'keywords:' line in the script
	 * header (searched in the first lines only), or null if none exists
	 */
	private String headerKeywords(final ScriptInfo si) {
		try (final BufferedReader reader = new BufferedReader(si.getReader())) {
			String line;
			for (int i = 0; i < 60 && (line = reader.readLine()) != null; i++) {
				final Matcher m = KEYWORDS_HEADER.matcher(line);
				if (m.matches()) return m.group(1);
			}
		} catch (final IOException | NullPointerException ignored) {
			// no reader available: script simply has no keywords
		}
		return null;
	}

	/** Search terms for the script language, inferred from the script's extension */
	private String languageKeywords(final ScriptInfo si) {
		// label may lack the extension, so favor path and name
		String name = si.getPath();
		if (name == null || name.lastIndexOf('.') < 0) name = si.getName();
		if (name == null || name.lastIndexOf('.') < 0) name = getScriptLabel(si);
		name = name.toLowerCase();
		final int dot = name.lastIndexOf('.');
		return switch ((dot < 0) ? "" : name.substring(dot)) {
			case ".py" -> "python,jython";
			case ".groovy" -> "groovy";
			case ".bsh" -> "beanshell";
			case ".scala" -> "scala";
			case ".js" -> "javascript";
			case ".ijm" -> "macro,imagej macro";
			default -> "script";
		};
	}

	private Icon getCmdFinderIcon() {
		if (cmdFinderIcon == null) cmdFinderIcon = IconFactory.menuIcon(GLYPH.CODE2, IconFactory.secondaryColor());
		return cmdFinderIcon;
	}

	private String[] getDirAndFilename(final String resourcePath) {
		if (resourcePath == null) return null;
		final String[] result = new String[2];
		final int slashIndex = resourcePath.lastIndexOf('/'); // path separator in JARs is always "/"
		if (slashIndex == -1) {
			result[0] = resourcePath;
			result[1] = resourcePath;
		} else {
			result[0] = resourcePath.substring(0, slashIndex);
			result[1] = resourcePath.substring(slashIndex);
		}
		return result;
	}

	/** Returns a UI list of SNT's 'Batch' scripts **/
	public JMenu getBatchScriptsMenu() {
		final JMenu menu = getMenu("Batch", DEMO_SCRIPT, true);
		for (int i = 0; i < menu.getItemCount(); i++) {
			final JMenuItem mItem = menu.getItem(i);
			mItem.setText(SNTUtils.stripExtension(mItem.getText()) + "...");
		}
		return menu;
	}

	/** Returns a UI list with all the bundled non-demo SNT scripts **/
	public JMenu getScriptsMenu() {
		return getScriptsMenu(DEMO_SCRIPT, true, "Analysis", "Batch", "Big_Data", "Render", "Skeletons_and_ROIs",
				"Spines_and_Varicosities", "Time-lapses", "Tracing", "Misc");
	}

	/**
	 * Returns a UI list with the bundled SNT scripts (specified directories only).
	 *
	 * @param excludePattern the exclusion pattern (e.g., {@link #DEMO_SCRIPT}).
	 *                       Null allowed.
	 * @param directories    the subset of directories (e.g., Analysis, Batch, etc.)
	 * @return the scripts menu
	 */
	public JMenu getScriptsMenu(final Pattern excludePattern, final String... directories) {
		return getScriptsMenu(excludePattern, false, directories);
	}

	private JMenu getScriptsMenu(final Pattern excludePattern, final boolean learnGroup, final String... directories) {
		final JMenu sMenu = new JMenu("Scripts");
		GuiUtils.MenuItems.addSeparator(sMenu, "Templates:", "https://imagej.net/plugins/snt/scripting#bundled-templates");
		for (final String dir : directories) {
			final JMenu menu = getMenu(dir, excludePattern, true);
			if (menu.getMenuComponents().length > 0)
				sMenu.add(menu);
		}
		if (learnGroup) {
			GuiUtils.MenuItems.addSeparator(sMenu, "Learn:");
			sMenu.add(getDemosMenu());
			final JMenu recipes = getMenu("Recipes", excludePattern, true);
			if (recipes.getMenuComponents().length > 0)
				sMenu.add(recipes);
		}

		// Held in an array: the list is replaced when scripts are reloaded
		final JMenu[] listMenu = { getFullListMenu() };
		final JMenuItem reloadMI = new JMenuItem("Reload Scripts...", IconFactory.menuIcon(GLYPH.REDO));
		reloadMI.addActionListener(e -> {
			final int oldCount = scripts.size();
			addLocalScripts();
			final int newCount = scripts.size();
			if (oldCount == newCount) {
				guiUtils.centeredMsg(newCount + " items loaded. No new scripts detected.", "List Reloaded");
				return;
			}
			final int listMenuPosition = sMenu.getPopupMenu().getComponentIndex(listMenu[0]);
			sMenu.remove(listMenu[0]);
			listMenu[0] = getFullListMenu();
			sMenu.insert(listMenu[0], listMenuPosition);
			sMenu.revalidate();
			guiUtils.centeredMsg((newCount-oldCount) +" new script(s) added to \"Scripts>Full List>\".", "New Script(s) Detected");
		});
		final JMenuItem mi1 = new JMenuItem("From Boilerplate...", IconFactory.menuIcon(GLYPH.FILE));
		mi1.addActionListener(e -> {
			final HashMap<String, String> map = new HashMap<>();
			map.put("BeanShell", "BSH.bsh");
			map.put("Groovy", "GVY.groovy");
			map.put("Python (Jython)", "PY.py");
			final String choice = guiUtils.getChoice("Language:", "New SNT Script",
					map.keySet().toArray(new String[0]), "");
			if (choice == null) return; // user pressed cancel

			final ClassLoader classloader = Thread.currentThread().getContextClassLoader();
			boolean save = true;
			try {
				getTextEditor().loadTemplate(
						classloader.getResource("script_templates/Neuroanatomy/Boilerplate/" + map.get(choice)));
			} catch (final NullPointerException ignored) {
				ui.error("Boilerpate script could not be retrieved. Use Script Editor's Templates>Neuroanatomy> instead.");
				save = false;
			} finally {
				getTextEditor().setVisible(true);
				if (save)
					getTextEditor().saveAs(
							getScriptsDir() + File.separator + "_SNT_script." + FileUtils.getExtension(map.get(choice)));
			}
		});
		final JMenuItem mi2 = new JMenuItem("From Clipboard...", IconFactory.menuIcon(GLYPH.CLIPBOARD));
		mi2.addActionListener(e -> newScriptFromClipboard());
		final JMenuItem mi3 = new JMenuItem("REPL", IconFactory.menuIcon(GLYPH.CODE));
		mi3.setToolTipText("Launch terminal to run and evaluate code in real time");
		mi3.addActionListener(e -> {
			final SNTREPL repl = new SNTREPL(SNTUtils.getContext());
			repl.setLocationRelativeTo(ui);
			SwingUtilities.invokeLater(() -> repl.setVisible(true));
		});

		// Helper scripts for script/agent development (script_templates/Neuroanatomy/Develop)
		final JMenu agentMenu = new JMenu("Agentic Scripting");
		agentMenu.setIcon(IconFactory.menuIcon(GLYPH.ROBOT));
		agentMenu.setToolTipText("Tools for scripting SNT with AI coding agents");
		final String aiKeywords = "AI,agent,LLM,Claude,Codex,Copilot,vibe coding,skill";
		final JMenuItem apiMI = developItem("API Lookup");
		final JMenuItem sessionMI = developItem("Inspect Session");
		if (apiMI != null) {
			apiMI.setIcon(IconFactory.menuIcon(GLYPH.SEARCH));
			apiMI.putClientProperty("cmdFinder-keywords", aiKeywords + ",classes,methods,javadoc");
			agentMenu.add(apiMI);
		}
		if (sessionMI != null) {
			sessionMI.setIcon(IconFactory.menuIcon(GLYPH.STETHOSCOPE));
			sessionMI.putClientProperty("cmdFinder-keywords", aiKeywords + ",state,debug");
			agentMenu.add(sessionMI);
		}
		final JMenuItem skillMI = new JMenuItem("Download Agent Skill...", IconFactory.menuIcon(GLYPH.ROBOT));
		skillMI.setToolTipText("Saves SNT's skill file for AI coding agents (e.g., Claude Code) to a snt/ folder");
		skillMI.putClientProperty("cmdFinder-keywords", aiKeywords + ",SKILL.md");
		skillMI.addActionListener(e -> downloadAgentSkill());
		agentMenu.add(skillMI);
		agentMenu.addSeparator();
		final JMenuItem jmi = GuiUtils.MenuItems.openHelpURL("Agentic Script Help",
				"https://imagej.net/plugins/snt/scripting#agentic-scripting");
		agentMenu.add(jmi);

		GuiUtils.MenuItems.addSeparator(sMenu, "All Scripts:");
		sMenu.add(listMenu[0]);
		sMenu.add(reloadMI);

		// Authoring tools, then the agent submenu
		GuiUtils.MenuItems.addSeparator(sMenu, "Develop:", "https://imagej.net/plugins/snt/scripting#develop-menu");
		final JMenu submenu = new JMenu("New Script");
		submenu.setIcon(IconFactory.menuIcon(GLYPH.PLUS));
		sMenu.add(submenu);
		submenu.add(mi1);
		submenu.add(mi2);
		sMenu.add(mi3);
		sMenu.add(agentMenu);

		if (ui != null) {
			final JMenuItem mi4 = new JMenuItem("Record... (Experimental)", IconFactory.menuIcon(GLYPH.CIRCLE));
			mi4.addActionListener(e -> {
				if (ui.getRecorder(false) == null) {
					ui.getRecorder(true).setVisible(true);
				} else {
					ui.error("Script Recorder is already open.");
				}
			});
			sMenu.addSeparator();
			sMenu.add(mi4);
		}

		sMenu.addSeparator();
		sMenu.add(about());
		return sMenu;
	}

	private static final String SKILL_RAW_URL = "https://raw.githubusercontent.com/morphonets/SNT/main/SKILL.md";
	private static final String SKILL_PAGE_URL = "https://github.com/morphonets/SNT/blob/main/SKILL.md";

	/** Returns the menu item of a bundled Develop script, or null if not found */
	private JMenuItem developItem(final String label) {
		for (final ScriptInfo si : scripts) {
			final String[] dirAndFile = getDirAndFilename(si.getPath());
			if (dirAndFile != null && dirAndFile[0].contains("Develop") && label.equals(getScriptLabel(si, true)))
				return menuItem(si, true);
		}
		return null;
	}

	private void downloadAgentSkill() {
		final File proposal = new File(new File(System.getProperty("user.home"), "snt"), "SKILL.md");
		final File dest = guiUtils.getSaveFile("Save SNT Agent Skill (SKILL.md)", proposal);
		if (dest == null) return; // canceled
		if (ui != null) ui.showStatus("Downloading SKILL.md...", false);
		final Thread t = new Thread(() -> {
			try {
				final File parent = dest.getAbsoluteFile().getParentFile();
				if (parent != null && !parent.exists() && !parent.mkdirs())
					throw new IOException("Could not create " + parent);
				final File tmp = SNTUtils.downloadToTempFile(SKILL_RAW_URL);
				java.nio.file.Files.copy(tmp.toPath(), dest.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
				SwingUtilities.invokeLater(() -> {
					if (ui != null) ui.showStatus("SKILL.md saved", true);
					final File folder = dest.getAbsoluteFile().getParentFile();
					final String hint = (folder != null && "snt".equals(folder.getName()))
							? "Place the snt folder in the skills directory of your AI agent (e.g., .claude/skills/)."
							: "To use it, place SKILL.md in a folder named snt within the skills directory of your "
									+ "AI agent (e.g., .claude/skills/snt/SKILL.md).";
					if (guiUtils.getConfirmation("Saved to " + dest.getAbsolutePath() + "\n\n" + hint, "Agent Skill Saved",
							"Reveal File", "OK")) {
                        try {
                            FileChooser.reveal(dest);
                        } catch (final IOException e) {
							SNTUtils.log("Could not open directory: " + e.getMessage());
						}
                    }
				});
			} catch (final IOException | java.net.URISyntaxException ex) {
				SNTUtils.error("SKILL.md download failed", ex);
				SwingUtilities.invokeLater(() -> {
					if (ui != null) ui.showStatus("Download failed", true);
					guiUtils.error("SKILL.md could not be downloaded. Opening its web page instead.");
					GuiUtils.openURL(SKILL_PAGE_URL);
				});
			}
		}, "SNT-skill-download");
		t.setDaemon(true);
		t.start();
	}

	public void openScript(final String folder, final String name) throws IllegalArgumentException{
		for (final ScriptInfo si : scripts) {
			final String path = si.getPath();
			if (path == null || (folder != null && !path.contains(folder))) continue;
			if (name.equals(getScriptLabel(si, true)) || name.equals(getScriptLabel(si, false))) {
				openScript(si); 
				MenuSelectionManager.defaultManager().clearSelectedPath();
				return;
			}
		}
		throw new IllegalArgumentException("Script not found");
	}

	public void runScript(final String folder, final String name) throws IllegalArgumentException{
		for (final ScriptInfo si : scripts) {
			final String path = si.getPath();
			if (path == null || (folder != null && !path.contains(folder))) continue;
			if (name.equals(getScriptLabel(si, true)) || name.equals(getScriptLabel(si, false))) {
				runScript(si); 
				return;
			}
		}
		throw new IllegalArgumentException("Script not found");
	}

	private JMenu getDemosMenu() { // Will include demo scripts
		final JMenu demoMenu = getMenu(null, NON_DEMO_SCRIPT, true);
		demoMenu.setText("Demos");
		demoMenu.setToolTipText("Demo scripts. Please save your work before running a demo mid-tracing");
		demoMenu.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.GRADUATION_CAP));
		return demoMenu;
	}

	private JMenu getFullListMenu() { // Will include _ALL_ scripts (no exclusions)
		final JMenu listMenu = getMenu(null, null, false);
		listMenu.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.LIST));
		return listMenu;
	}

	private String getScriptLabel(final ScriptInfo si, final boolean trimExtension) {
		final String label = (trimExtension) ? SNTUtils.stripExtension(getScriptLabel(si)) : getScriptLabel(si);
		return label.replace('_', ' ');
	}

	private String getScriptLabel(final ScriptInfo si) {
		String label = si.getLabel();
		if (label != null) return label;
		label = si.getName();
		if (label != null) return label;
		label = si.getPath();
		if (label != null) {
			int idx = label.lastIndexOf('/'); // "/" seems to be used in all OSes!?
			if (idx > 0) return label.substring(idx + 1);
			idx = label.lastIndexOf(File.separator); // In case Windows uses it
			if (idx > 0) return label.substring(idx + 1);
		}
		return si.getIdentifier(); // never null
	}

	private JMenuItem about() {
		final JMenuItem mItem = new JMenuItem("About SNT Scripts...");
		mItem.setIcon(IconFactory.menuIcon(IconFactory.GLYPH.QUESTION_CIRCLE));
		final String scriptsDir = getScriptsDirPath();
		mItem.addActionListener(e -> guiUtils.showHTMLDialog(
            "<HTML><div WIDTH=500>This menu lists scripting routines that " //
            + "<a href='https://imagej.net/plugins/snt/scripting'>enhance SNT functionality</a>. " //
            + "The list is automatically populated at startup.<br><br>" //
            + "To have your own scripts listed here, save them in the " //
			+ ((scriptsDir == null)
					? "<tt>scripts</tt> directory "
					: "<a href='" + java.nio.file.Paths.get(scriptsDir).toUri() + "'>scripts directory</a> ")
            + "while including <i>SNT</i> in the filename (e.g., <tt>" //
            + getScriptsDirPath() + File.separator + "My_SNT_script.py</tt>) <br><br>" //
            + "Many other programming examples are available through the Script Editor's " //
            + "<i>Templates> Neuroanatomy></i> menu.<br>Please submit a pull request to " //
            + "<a href='https://github.com/morphonets/SNT/'>SNT's repository</a> if " //
            + "you would like to have your scripts distributed with SNT.",
            "About SNT Scripts...", true));
		return mItem;
	}

	private void newScriptFromClipboard() {
		try {
			final String data = (String) java.awt.Toolkit.getDefaultToolkit().getSystemClipboard()
					.getData(java.awt.datatransfer.DataFlavor.stringFlavor);
			final String ext = guessScriptingLanguage(data);
			final String title = (".py".equals(ext)) ? "clipboard_code" : "ClipboardCode";
			getTextEditor().createNewDocument(title + ext, data);
			getTextEditor().setVisible(true);
			if (ext.isEmpty())
				new GuiUtils(getTextEditor()).centeredMsg(
						"Unable to detect scripting language. Please define it using the Language> menu.",
						"Unknown Language");
		} catch (final UnsupportedFlavorException | HeadlessException | IOException ignored) {
			guiUtils.error("No script could be extracted from the clipboard.");
		}
	}

	private static String guessScriptingLanguage(final String text) {
		boolean javaKeyword;
		boolean javaComment = false;
		boolean groovyKeyword = false;
		boolean pythonComment = false;
		boolean pythonKeyword = false;
		try (final Scanner scanner = new Scanner(text)) {
			while (scanner.hasNextLine()) {
				final String l = scanner.nextLine().trim();
				if (l.startsWith("#@"))
					continue; // script parameter
				javaComment |= l.startsWith("//");
				javaKeyword = l.contains("new ");
				groovyKeyword |= (!l.endsWith(";") || javaKeyword || l.startsWith("def "));
				pythonComment |= l.startsWith("#");
				pythonKeyword |= l.startsWith("from ");
				if (groovyKeyword && (javaKeyword || javaComment))
					return ".groovy";
				if (pythonKeyword && pythonComment)
					return ".py";
            }
		}
		return "";
	}

	public static void newScript(final String contents, final String scriptNameWithExtension) {
		final Runnable show = () -> {
			final TextEditor ed = getSharedEditor(SNTUtils.getContext());
			ed.createNewDocument(scriptNameWithExtension, contents);
			ed.setVisible(true);
		};
		if (SwingUtilities.isEventDispatchThread()) {
			show.run();
		} else {
			SwingUtilities.invokeLater(show);
		}
	}

	private static final String RECIPES_DIR = "script_templates/Neuroanatomy/Recipes/";
	// Block shown only when a recipe is opened raw (Scripts menu, Script Editor templates): removed on load
	private static final Pattern RECIPE_NOTE = Pattern
			.compile("(?s)[ \\t]*// >>> TEMPLATE-NOTE.*?// <<< TEMPLATE-NOTE[ \\t]*\\R?");
	// Placeholders in recipes, e.g., #{INPUT_PATH}
	private static final Pattern RECIPE_PLACEHOLDER = Pattern.compile("#\\{([A-Z][A-Z0-9_]*)}");

	/**
	 * Loads a recipe from the {@code script_templates/Neuroanatomy/Recipes/} resource directory. The template note
	 * (the block delimited by {@code // >>> TEMPLATE-NOTE} and {@code // <<< TEMPLATE-NOTE}) is removed
	 *
	 * @param recipeName the file name, e.g., "BigViewerRecording.groovy"
	 * @return the script contents
	 * @throws IOException if the recipe could not be read
	 */
	public static String loadRecipe(final String recipeName) throws IOException {
		final ClassLoader classloader = Thread.currentThread().getContextClassLoader();
		try (final InputStream is = classloader.getResourceAsStream(RECIPES_DIR + recipeName)) {
			if (is == null)
				throw new FileNotFoundException(recipeName + " not found in " + RECIPES_DIR);
			final String script = new BufferedReader(new InputStreamReader(is)).lines()
					.collect(Collectors.joining("\n"));
			return RECIPE_NOTE.matcher(script).replaceAll("");
		}
	}

	/**
	 * Loads a recipe and replaces its {@code #{KEY}} placeholders. Numbers are inserted as is. Other values are
	 * inserted as text escaped for a single-quoted string (backslashes and single quotes), so the template
	 * must quote string placeholders itself
	 *
	 * @param recipeName the file name, e.g., "ChannelUnmixing.groovy"
	 * @param values     the value of each placeholder
	 * @return the script contents
	 * @throws IOException           if the recipe could not be read
	 * @throws IllegalStateException if the recipe has placeholders without a value
	 */
	public static String fillRecipe(final String recipeName, final Map<String, ?> values) throws IOException {
		final String template = loadRecipe(recipeName);
		final Matcher m = RECIPE_PLACEHOLDER.matcher(template);
		final StringBuilder sb = new StringBuilder();
		final Set<String> missing = new LinkedHashSet<>();
		final Set<String> used = new HashSet<>();
		while (m.find()) {
			final String key = m.group(1);
			final Object value = values.get(key);
			if (value == null) {
				missing.add(key);
				continue;
			}
			used.add(key);
			final String text = (value instanceof Number) ? value.toString()
					: value.toString().replace("\\", "\\\\").replace("'", "\\'");
			m.appendReplacement(sb, Matcher.quoteReplacement(text));
		}
		if (!missing.isEmpty())
			throw new IllegalStateException(recipeName + ": no value for placeholder(s) " + missing);
		m.appendTail(sb);
		for (final String key : values.keySet()) {
			if (!used.contains(key))
				SNTUtils.log(recipeName + ": unused value for '" + key + "'");
		}
		return sb.toString();
	}

	/**
	 * Opens a recipe in the Script Editor after replacing its placeholders (see {@link #fillRecipe})
	 *
	 * @param recipeName the file name, e.g., "ChannelUnmixing.groovy"
	 * @param values     the value of each placeholder. Null if the recipe has none
	 * @param scriptName the name of the new script (with extension). Null to use the recipe name
	 * @throws IOException           if the recipe could not be read
	 * @throws IllegalStateException if the recipe has placeholders without a value
	 */
	public static void newRecipe(final String recipeName, final Map<String, ?> values, final String scriptName)
			throws IOException {
		final String script = (values == null) ? loadRecipe(recipeName) : fillRecipe(recipeName, values);
		newScript(script, (scriptName == null) ? recipeName : scriptName);
	}

	public static String getBoilerplateScript(final String extension) {
		final ClassLoader classloader = Thread.currentThread().getContextClassLoader();
		final InputStream is = classloader.getResourceAsStream("script_templates/Neuroanatomy/Boilerplate/"
				+ getBoilerPlateFile(extension));
        assert is != null;
        final String script = new BufferedReader(new InputStreamReader(is)).lines().collect(Collectors.joining("\n"));
        // Boilerplate files have a hardwired requireVersion() call: inject the running SNT version so templates don't
		// lag behind the release they were generated from
        final Matcher matcher = REQUIRE_VERSION_PATTERN.matcher(script);
        final StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            matcher.appendReplacement(sb, Matcher.quoteReplacement(matcher.group(1) + SNTUtils.VERSION + matcher.group(2)));
        }
        matcher.appendTail(sb);
        return sb.toString();
	}

	public static boolean runScript(final String dir, final String file, final Map<String, Object> inputMap) {
		final ClassLoader classloader = Thread.currentThread().getContextClassLoader();
		final InputStream is = classloader.getResourceAsStream(dir + "/" + file);
		if (is == null)
			throw new IllegalArgumentException("Resource does not exist: '" + dir + "/" + file + "'" );
		final ScriptService sService = SNTUtils.getContext().getService(ScriptService.class);
        return sService.run(file, new InputStreamReader(is), true, inputMap) != null;
	}

	/**
	 * Runs the specified script known to {@link ScriptService}.
	 *
	 * @param scriptPath the script path as registered in ScriptService, (e.g., File/Open_Samples/Comparing_Lengths.ijm
	 *                   or File > Open Samples > Comparing Lengths)
	 * @return whether the script was executed
	 */
	public static boolean runScript(final String scriptPath) {
		final ScriptService sService = SNTUtils.getContext().getService(ScriptService.class);
		for (final ScriptInfo si : sService.getScripts()) {
			if (scriptPath.equals(si.getPath()) || (si.getMenuPath() != null && scriptPath.equals(si.getMenuPath().getMenuString()))) {
				sService.run(si, true, (Object) null);
				return true;
			}
		}
		return false;
	}

	private static String getBoilerPlateFile(final String extension) {
		final String ext = extension.toLowerCase();
		if (ext.contains("bsh"))
			return "BSH.bsh";
		if (ext.contains("py"))
			return "PY.py";
		return "GVY.groovy";
	}
}
