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

import java.awt.*;
import java.io.File;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

import javax.swing.*;

import ij3d.Utils;
import org.jogamp.vecmath.Color3f;
import org.scijava.prefs.PrefService;
import org.scijava.util.VersionUtils;

import com.formdev.flatlaf.FlatLaf;

import ij.Prefs;
import ij.io.FileInfo;
import ij3d.Content;
import ij3d.ContentConstants;
import sc.fiji.snt.gui.GuiUtils;
import sc.fiji.snt.util.SNTColor;

/**
 * Class handling SNT preferences.
 *
 * @author Tiago Ferreira
 */
public class SNTPrefs { // TODO: Adopt PrefService

	static { net.imagej.patcher.LegacyInjector.preinit(); } // required for _every_ class that imports ij. classes


	/*
	 * How much closer (linear distance) a node outside the isolated arbor must be, relative to the best hit inside it,
	 * before it is allowed to win in selectNearestPathToMousePointer().  Only applied while tree isolation is active;
	 * see that method's isolation-bias comment
	 */
	public static final double NEAREST_PATH_ISOLATION_BIAS = 1.5;

	/* Colors */
	public static final Color DEFAULT_SELECTED_COLOR = Color.GREEN;
	public static final Color DEFAULT_DESELECTED_COLOR = Color.MAGENTA;
	protected static final Color3f DEFAULT_SELECTED_COLOR3F = Utils.toColor3f(Color.GREEN);
	protected static final Color3f DEFAULT_DESELECTED_COLOR3F = Utils.toColor3f(Color.MAGENTA);
	// Okabe-Ito yellow/sky-blue: safe alternative to the green/magenta defaults above for red-green color vision
	// deficiencies. These are high-luminance, so they should stay legible against the dark background of fluorescent
	// images
	public static final Color COLORBLIND_SAFE_SELECTED_COLOR = SNTColor.colorBlindSafeYellow();
	public static final Color COLORBLIND_SAFE_DESELECTED_COLOR = SNTColor.colorBlindSafeBlue();
	/** Default state of the "Enforce default colors over Path Manager tags" option */
	public static final boolean DEFAULT_ENFORCE_DEFAULT_PATH_COLORS = false;
	private static Color selectedColor = DEFAULT_SELECTED_COLOR;
	private static Color deselectedColor = DEFAULT_DESELECTED_COLOR;
	private boolean displayCustomPathColors = !DEFAULT_ENFORCE_DEFAULT_PATH_COLORS;

	/* Tracing */
	private boolean requireShiftToFork;
	private boolean activateFinishedPath;
	private boolean autoCanvasActivation;
	private boolean scrollDiameter;

	public static final String NO_IMAGE_ASSOCIATED_DATA = "noImgData";
	public static final String RESIZE_REQUIRED = "resizeNeeded";
	public static final String RESTORE_LOADED_IMGS = "restoreLoadedImgs";
	public static final String AUTOSAVE_KEY = "tracespath";
	public static final String SPLIT_FILLS_KEY = "splitfills";
	public static final int MAX_UNDO_STEPS = 20;

	/** Boolean identifiers */
	private static final int DRAW_DIAMETERS = 1;
	private static final int SNAP_CURSOR = 2;
	public static final int REQUIRE_SHIFT_FOR_FORK = 4;
	private static final int AUTO_CANVAS_ACTIVATION = 8;
	private static final int AUTO_SELECTION_FINISHED_PATH = 16;
	private static final int USE_THREE_PANE = 32;
	private static final int USE_3D_VIEWER = 64;
	private static final int FORCE_2D_DISPLAY_CANVAS = 128;
	private static final int AUTO_LOAD_CT = 256;
	// Visibility of paths: NB: Do not store the 'hide deselected' preference as it causes
	// no paths to be displayed at startup when active, which is unexpected for most users
	private static final int JUST_ACTIVE_CT = 512;
	private static final int STORE_WIN_LOCATIONS = 1024;
	private static final int ENFORCE_DEFAULT_PATH_COLORS = 2048;
	private static final int DEBUG = 4096;
	private static final int COMPRESSED_XML = 8192;
	private static final int SOMA_TRIANGLE = 16384;
	private static final int SCROLL_DIAMETER = 32768;

	/** Pref keys */
	private static final int UNSET_PREFS = -1;
	private static final String BOOLEANS = "tracing.snt.booleans";
	private static final String SNAP_XY = "tracing.snt.xysnap";
	private static final String SNAP_Z = "tracing.snt.zsnap";
	private static final String PATHWIN_LOC = "tracing.snt.pwloc";
	private static final String FILLWIN_LOC = "tracing.snt.fwloc";
	private static final String FILTERED_IMG_PATH = "tracing.snt.fipath";
	private static final String VERSION_CHECK = "tracing.snt.version";
	private static final String WORKSPACE_KEY = "tracing.snt.workspace";
	private static final String NEXT_IMG_FILTER_KEY = "tracing.snt.nextimg";
	private static final String FAST_CROP_MATERIALIZATION_KEY = "tracing.snt.fastcropmat";
	private static final String FIRST_RUN_KEY = "tracing.snt.firstrun";
	private static final String CANVAS_COLOR_PREFIX = "snt.canvascolor.";

	/** recent directory */
	private static File recentDir;
	/** temp preferences (forgotten after the program exits) */
	private volatile static HashSet<String> tempKeys;

	private final SNT snt;
	private static PrefService prefService;
	private int currentBooleans;
	private boolean ij1ReverseSliderOrder;
	private boolean ij1PointerCursor;
	private int resFactor3Dcontent = -1;
	private File workspaceDirectory;

	/**
	 * Constructs a new SNTPrefs instance for the specified SNT instance.
	 *
	 * @param snt the SNT instance to manage preferences for
	 */
	public SNTPrefs(final SNT snt) {
		this.snt = snt;
		prefService = snt.getContext().getService(PrefService.class);
		getBooleans();
		storeIJ1Prefs();
		imposeIJ1Prefs();
		wipeSessionPrefs();
	}

	protected int get3DViewerResamplingFactor() {
		if (resFactor3Dcontent == -1) {
			resFactor3Dcontent = Content.getDefaultResamplingFactor(snt
					.getImagePlus(), ContentConstants.VOLUME);
		}
		return resFactor3Dcontent;
	}

	protected void set3DViewerResamplingFactor(final int factor) {
		if (factor == -1) {
			resFactor3Dcontent = Content.getDefaultResamplingFactor(snt
					.getImagePlus(), ContentConstants.VOLUME);
		}
		else {
			resFactor3Dcontent = factor;
		}
	}

	private void storeIJ1Prefs() {
		ij1ReverseSliderOrder = Prefs.reverseNextPreviousOrder;
		ij1PointerCursor = Prefs.usePointerCursor;
	}

	/**
	 * Gets a boolean preference value.
	 *
	 * @param key the preference key
	 * @param defaultValue the default value if the key is not found
	 * @return the boolean preference value
	 */
	public boolean getBoolean(final String key, final boolean defaultValue) {
		return prefService.getBoolean(SNTPrefs.class, key, defaultValue);
	}

	/**
	 * Gets a string preference value.
	 *
	 * @param key the preference key
	 * @param defaultValue the default value if the key is not found
	 * @return the string preference value
	 */
	public String get(final String key, final String defaultValue) {
		return prefService.get(SNTPrefs.class, key, defaultValue);
	}

	/**
	 * Sets a string preference value.
	 *
	 * @param key the preference key
	 * @param value the value to set
	 */
	public void set(final String key, final String value) {
		if (value == null)
			prefService.remove(SNTPrefs.class, key);
		else
			prefService.put(SNTPrefs.class, key, value);
	}

	/**
	 * Sets a boolean preference value.
	 *
	 * @param key the preference key
	 * @param defaultValue the value to set
	 */
	public void set(final String key, final boolean defaultValue) {
		prefService.put(SNTPrefs.class, key, defaultValue);
	}

	/**
	 * Gets a persisted canvas color (e.g., "Temporary paths").
	 *
	 * @param id the color identifier
	 * @return the stored color, or null if unset (i.e., default applies)
	 */
	public Color getCanvasColor(final String id) {
		final String s = get(CANVAS_COLOR_PREFIX + id, null);
		if (s == null) return null;
		try {
			return SNTColor.fromString(s);
		} catch (final RuntimeException ignored) {
			return null;
		}
	}

	/**
	 * Persists a canvas color.
	 *
	 * @param id the color identifier
	 * @param color the color to store. Null clears the stored value
	 */
	public void setCanvasColor(final String id, final Color color) {
		set(CANVAS_COLOR_PREFIX + id, (color == null) ? null : SNTColor.colorToString(color));
	}

	/**
	 * Gets a temporary boolean preference value that will be cleared at session end.
	 *
	 * @param key the preference key
	 * @param defaultValue the default value if the key is not found
	 * @return the boolean preference value
	 */
	public boolean getTemp(final String key, final boolean defaultValue) {
		final String k = "snt." + key;
		return Prefs.get(k, defaultValue);
	}

	/**
	 * Sets a temporary boolean preference value that will be cleared at session end.
	 *
	 * @param key the preference key
	 * @param value the value to set
	 */
	public void setTemp(final String key, final boolean value) {
		final String k = "snt." + key;
		Prefs.set(k, value);
		tempKeys.add(k);
	}

	/**
	 * Gets a temporary string preference value that will be cleared at session end.
	 *
	 * @param key the preference key
	 * @param defaultValue the default value if the key is not found
	 * @return the string preference value
	 */
	public String getTemp(final String key, final String defaultValue) {
		final String k = "snt." + key;
		return Prefs.get(k, defaultValue);
	}

	/**
	 * Sets a temporary string preference value that will be cleared at session end.
	 *
	 * @param key the preference key
	 * @param value the value to set
	 */
	public void setTemp(final String key, final String value) {
		final String k = "snt." + key;
		Prefs.set(k, value);
		tempKeys.add(k);
	}

	public File getAutosaveFile() {
		final String autosavePath = getTemp(SNTPrefs.AUTOSAVE_KEY, null);
		return (autosavePath == null) ? null : new File(autosavePath);
	}

	public void setAutosaveFile(final File file) {
		setTemp(SNTPrefs.AUTOSAVE_KEY,
				(file != null && SNTUtils.fileAvailable(file)) ? file.getAbsolutePath() : null);
	}

	private static void wipeSessionPrefs() {
		if (tempKeys == null) {
			tempKeys = new HashSet<>();
		} else {
			tempKeys.forEach(key -> Prefs.set(key, null));
			tempKeys.clear();
		}
	}

	private void imposeIJ1Prefs() {
		Prefs.reverseNextPreviousOrder = true; // required for scroll wheel
		// z-tracing
		Prefs.usePointerCursor = false; // required for tracing mode/editing mode
		// distinction
	}

	private void restoreIJ1Prefs() {
		Prefs.reverseNextPreviousOrder = ij1ReverseSliderOrder;
		Prefs.usePointerCursor = ij1PointerCursor;
	}

	private int getDefaultBooleans() {
		return DRAW_DIAMETERS + COMPRESSED_XML + FORCE_2D_DISPLAY_CANVAS + SCROLL_DIAMETER + JUST_ACTIVE_CT;
	}

	private void getBooleans() {
		// Somehow Prefs.getInt() fails. We'll cast from double instead
		currentBooleans = (int) Prefs.get(BOOLEANS, UNSET_PREFS);
		if (currentBooleans == UNSET_PREFS) currentBooleans = getDefaultBooleans();
	}

	protected void loadPluginPrefs() {
		getBooleans();
		autoCanvasActivation = getPref(AUTO_CANVAS_ACTIVATION);
		activateFinishedPath = getPref(AUTO_SELECTION_FINISHED_PATH);
		requireShiftToFork = getPref(REQUIRE_SHIFT_FOR_FORK);
		scrollDiameter = getPref(SCROLL_DIAMETER);
		snt.manualRadius = scrollDiameter ? 0 : SNT.SCROLL_DIAMETER_DISABLED;
		snt.snapCursor = !snt.tracingHalted && getPref(SNAP_CURSOR);
		snt.setDrawDiameters(getPref(DRAW_DIAMETERS));
		displayCustomPathColors = !getPref(ENFORCE_DEFAULT_PATH_COLORS);
		snt.setShowOnlyActiveCTposPaths(getPref(JUST_ACTIVE_CT), false);
		if (!SNTUtils.isDebugMode()) SNTUtils.setDebugMode(getPref(DEBUG));
		snt.cursorSnapWindowXY = withinBoundaries(
				(int) Prefs.get(SNAP_XY, 4),
				SNT.MIN_SNAP_CURSOR_WINDOW_XY,
				SNT.MAX_SNAP_CURSOR_WINDOW_XY);
		snt.cursorSnapWindowZ = withinBoundaries(
				(int) Prefs.get(SNAP_Z, 0),
				SNT.MIN_SNAP_CURSOR_WINDOW_Z,
				Math.min(SNT.MAX_SNAP_CURSOR_WINDOW_Z, snt.depth));
		final String fIPath = Prefs.get(FILTERED_IMG_PATH, null);
		if (fIPath != null) snt.setSecondaryImage(new File(fIPath));
	}

	private int withinBoundaries(final int value, final int min, final int max) {
		if (value < min) return min;
		return Math.min(value, max);
	}

	@Deprecated
	protected void loadStartupPrefs() {
		// snt.forceGrayscale = getPref(ENFORCE_LUT);
		// snt.look4oofFile = getPref(LOOK_FOR_OOF);
		// snt.look4tubesFile = getPref(LOOK_FOR_TUBES);
		// snt.look4tracesFile = getPref(LOOK_FOR_TRACES);
		snt.setSinglePane(!getPref(USE_THREE_PANE));
		snt.use3DViewer = getPref(USE_3D_VIEWER);
	}

	public boolean getPref(final int key) {
		return (currentBooleans & key) != 0;
	}

	@Deprecated
	protected void saveStartupPrefs() {
		// setPref(USE_THREE_PANE, !snt.getSinglePane());
		setPref(USE_3D_VIEWER, snt.use3DViewer);
		Prefs.set(BOOLEANS, currentBooleans);
		Prefs.savePreferences();
	}

	protected void savePluginPrefs(final boolean restoreIJ1prefs) {
		setSaveCompressedTraces(isSaveCompressedTraces());
		set2DDisplayCanvas(is2DDisplayCanvas());
		setPref(AUTO_CANVAS_ACTIVATION, autoCanvasActivation);
		setPref(SCROLL_DIAMETER, scrollDiameter);
		setPref(AUTO_SELECTION_FINISHED_PATH, activateFinishedPath);
		setPref(REQUIRE_SHIFT_FOR_FORK, requireShiftToFork);

		if (!snt.tracingHalted) setPref(SNAP_CURSOR, snt.snapCursor);
		Prefs.set(SNAP_XY, snt.cursorSnapWindowXY);
		Prefs.set(SNAP_Z, snt.cursorSnapWindowZ);
		setPref(DRAW_DIAMETERS, snt.getDrawDiameters());
		setPref(ENFORCE_DEFAULT_PATH_COLORS, !displayCustomPathColors);
		setPref(JUST_ACTIVE_CT, snt.showOnlyActiveCTposPaths);
		setPref(AUTO_LOAD_CT, snt.autoCT);
		setPref(DEBUG, SNTUtils.isDebugMode());
		Prefs.set(BOOLEANS, currentBooleans);
		if (isSaveWinLocations()) {
			final SNTUI rd = snt.getUI();
			if (rd == null) return;
			final PathManagerUI pw = rd.getPathManager();
			if (pw != null) Prefs.saveLocation(PATHWIN_LOC, pw.getLocation());
			final FillManagerUI fw = rd.getFillManager();
			if (fw != null) Prefs.saveLocation(FILLWIN_LOC, fw.getLocation());
		}
		if (snt.getFilteredImageFile() != null) {
			Prefs.set(FILTERED_IMG_PATH, snt.getFilteredImageFile().getAbsolutePath());
		}
		wipeSessionPrefs();
		if (restoreIJ1prefs) restoreIJ1Prefs();
		clearLegacyPrefs();
		Prefs.savePreferences();
	}

	/**
	 * Checks if 2D display canvas is forced.
	 *
	 * @return true if 2D display canvas is forced, false otherwise
	 */
	public boolean is2DDisplayCanvas() {
		return getPref(FORCE_2D_DISPLAY_CANVAS);
	}

	/**
	 * Sets whether to force 2D display canvas.
	 *
	 * @param bool true to force 2D display canvas, false otherwise
	 */
	public void set2DDisplayCanvas(final boolean bool) {
		setPref(FORCE_2D_DISPLAY_CANVAS, bool);
	}

	/**
	 * Checks if traces should be saved in compressed format.
	 *
	 * @return true if compressed traces are enabled, false otherwise
	 */
	public boolean isSaveCompressedTraces() {
		return getPref(COMPRESSED_XML);
	}

	/**
	 * Sets whether to save traces in compressed format.
	 *
	 * @param bool true to enable compressed traces, false otherwise
	 */
	public void setSaveCompressedTraces(final boolean bool) {
		setPref(COMPRESSED_XML, bool);
	}

	/**
	 * Sets whether single-node paths tagged as are rendered w/ triangular shape.
	 *
	 * @return true if triangular shape is enable, false otherwise
	 */
	public boolean isSomaDisplayTriangle() {
		return getPref(SOMA_TRIANGLE);
	}

	/**
	 * Sets whether single-node paths tagged as soma should render w/ triangular shape.
	 *
	 * @param bool true to enable triangular shape, false for default representation
	 */
	public void setSomaDisplayTriangle(final boolean bool) {
		setPref(SOMA_TRIANGLE, bool);
	}

	/**
	 * Checks if window locations should be saved and restored.
	 *
	 * @return true if window locations are saved, false otherwise
	 */
	public boolean isSaveWinLocations() {
		return getPref(STORE_WIN_LOCATIONS);
	}

	/**
	 * Sets whether window locations should be saved and restored.
	 *
	 * @param value true to save window locations, false otherwise
	 */
	public void setSaveWinLocations(final boolean value) {
		setPref(STORE_WIN_LOCATIONS, value);
	}

	protected static void setFirstRunAfterUpdate(final boolean b) {
		Prefs.set(VERSION_CHECK, (b) ? null : SNTUtils.VERSION);
	}

	/**
	 * Checks if this is the first run after an SNT update.
	 *
	 * @return true if this is the first run after an update, false otherwise
	 */
	public static boolean firstRunAfterUpdate() {
		final String lastVersion = Prefs.get(VERSION_CHECK, null);
		Prefs.set(VERSION_CHECK, SNTUtils.VERSION);
		return lastVersion == null || VersionUtils.compare(SNTUtils.VERSION, lastVersion) > 0;
	}

	/**
	 * Checks if SNT has ever been run before on this system, consuming the check in the process: the very first
	 * call ever made to this method returns {@code true}; every call after that returns {@code false}.
	 *
	 * @return true only the very first time this is ever called (or after preferences have been cleared)
	 */
	public static boolean firstRun() {
		final boolean first = !Prefs.get(FIRST_RUN_KEY, false);
		if (first) Prefs.set(FIRST_RUN_KEY, true);
		return first;
	}

	/**
	 * Sets the number of threads to use for multi-threaded operations.
	 *
	 * @param n the number of threads (if less than 1, uses available processors)
	 */
	public static void setThreads(int n) {
		Prefs.setThreads((n < 1) ? Runtime.getRuntime().availableProcessors() : n);
	}

	/**
	 * Gets the current look and feel preference.
	 *
	 * @return the look and feel class name
	 */
	public static String getLookAndFeel() {
		return Prefs.get("snt.laf", getDefaultLookAndFeel());
	}

	/**
	 * Sets the look and feel preference.
	 *
	 * @param laf the look and feel class name
	 */
	public static void setLookAndFeel(final String laf) {
		Prefs.set("snt.laf", laf);
	}

	/**
	 * Gets whether SNT's open/save dialogs should use the OS native file dialogs (FlatLaf's {@code SystemFileChooser})
	 * instead of SNT's own {@code FileChooser}.
	 *
	 * @return true if native OS file dialogs should be used when possible
	 */
	public static boolean getUseNativeFileChooser() {
		return Prefs.get("snt.nativeFileChooser", false);
	}

	/**
	 * Sets whether SNT's simple open/save dialogs should use native OS file dialogs.
	 *
	 * @param useNative the new preference
	 * @see #getUseNativeFileChooser()
	 */
	public static void setUseNativeFileChooser(final boolean useNative) {
		Prefs.set("snt.nativeFileChooser", useNative);
	}

	/**
	 * Gets whether the SNT button is auto-installed in the IJ toolbar at Fiji startup.
	 *
	 * @return true if the button is loaded at startup (the default)
	 */
	public static boolean getAutoLoadToolbarButton() {
		return Prefs.get("snt.tool.autoload", true);
	}

	/**
	 * Sets whether the SNT button should be auto-installed in the IJ toolbar at Fiji startup.
	 *
	 * @param autoLoad the new preference
	 * @see #getAutoLoadToolbarButton()
	 */
	public static void setAutoLoadToolbarButton(final boolean autoLoad) {
		Prefs.set("snt.tool.autoload", autoLoad);
	}

	/* BVV (persistent, see ij.Prefs). Interpretation of the values (presets, limits) is up to sc.fiji.snt.viewer.BvvUtils */
	private static final String BVV_RENDER_QUALITY_KEY = "snt.bvv.renderQuality";
	private static final String BVV_CACHE_MB_KEY = "snt.bvv.cacheSizeMB";
	private static final String BVV_CACHE_NO_ASK_KEY = "snt.bvv.cacheNoAsk";
	private static final String BVV_FETCHERS_KEY = "snt.bvv.fetcherThreads";
	private static final String BVV_MAX_STEP_KEY = "snt.bvv.maxStepInVoxels";
	/** Default (and lower/upper limits of) BVV's maximum ray-marching step, in voxels */
	public static final double BVV_DEFAULT_MAX_STEP = 1.0;
	public static final double BVV_MIN_MAX_STEP = 0.1;
	public static final double BVV_MAX_MAX_STEP = 8.0;

	/** @return the name of the persisted BVV render quality preset, or null if none has been set */
	public static String getBvvRenderQuality() {
		return Prefs.get(BVV_RENDER_QUALITY_KEY, null);
	}

	/** @param name the name of the BVV render quality preset to persist, or null to restore the default */
	public static void setBvvRenderQuality(final String name) {
		Prefs.set(BVV_RENDER_QUALITY_KEY, name);
	}

	/** @return the persisted BVV GPU tile cache size (MB). 0 means automatic */
	public static int getBvvCacheMB() {
		return Math.max(0, (int) Prefs.get(BVV_CACHE_MB_KEY, 0)); // Prefs.getInt() is unreliable, see above
	}

	/** @param mb the BVV GPU tile cache size (MB) to persist. 0 means automatic */
	public static void setBvvCacheMB(final int mb) {
		Prefs.set(BVV_CACHE_MB_KEY, Math.max(0, mb));
	}

	/** @return the persisted number of BVV tile fetcher threads. 0 means automatic */
	public static int getBvvFetchers() {
		return Math.max(0, (int) Prefs.get(BVV_FETCHERS_KEY, 0));
	}

	/** @param n the number of BVV tile fetcher threads to persist. 0 means automatic */
	public static void setBvvFetchers(final int n) {
		Prefs.set(BVV_FETCHERS_KEY, Math.max(0, n));
	}

	/** @return whether the user opted out of BVV's GPU tile cache prompt */
	public static boolean isBvvCachePromptSuppressed() {
		return Prefs.get(BVV_CACHE_NO_ASK_KEY, false);
	}

	public static void setBvvCachePromptSuppressed(final boolean suppress) {
		Prefs.set(BVV_CACHE_NO_ASK_KEY, suppress);
	}

	/**
	 * Screen-space radius (pixels) within which Bdv/Bvv interactions snap to existing paths: fork points, "Continue
	 * Extending" end-points and 'Quick Connect'. Not user-adjustable (yet)
	 */
	public static final double BIG_VIEWER_PICK_RADIUS_PX = 150;

	/** @return the screen-space radius (pixels) within which Bdv/Bvv interactions snap to existing paths */
	public static double getBigViewerPickRadius() {
		return BIG_VIEWER_PICK_RADIUS_PX;
	}

	/** @return the persisted BVV maximum ray-marching step (voxels), within its limits */
	public static double getBvvMaxStep() {
		final double step = Prefs.get(BVV_MAX_STEP_KEY, BVV_DEFAULT_MAX_STEP);
		return (Double.isNaN(step)) ? BVV_DEFAULT_MAX_STEP : Math.max(BVV_MIN_MAX_STEP, Math.min(BVV_MAX_MAX_STEP, step));
	}

	public static void setBvvMaxStep(final double step) {
		Prefs.set(BVV_MAX_STEP_KEY, step);
	}

	/** Restores the defaults of all BVV preferences */
	public static void clearBvvPrefs() {
		Prefs.set(BVV_RENDER_QUALITY_KEY, null);
		Prefs.set(BVV_CACHE_MB_KEY, null);
		Prefs.set(BVV_CACHE_NO_ASK_KEY, null);
		Prefs.set(BVV_FETCHERS_KEY, null);
		Prefs.set(BVV_MAX_STEP_KEY, null);
	}

	/**
	 * Gets the current number of threads setting.
	 *
	 * @return the number of threads
	 */
	public static int getThreads() {
		return Prefs.getThreads();
	}

	private void setPref(final int key, final boolean value) {
		if (value) currentBooleans |= key;
		else currentBooleans &= ~key;
	}

	protected Point getPathWindowLocation() {
		return Prefs.getLocation(PATHWIN_LOC);
	}

	protected Point getFillWindowLocation() {
		return Prefs.getLocation(FILLWIN_LOC);
	}

	protected void resetOptions() {
		clearAll();
		currentBooleans = UNSET_PREFS;
	}

	public static void clearAll() {
		clearLegacyPrefs();
		Prefs.setThreads(Runtime.getRuntime().availableProcessors());
		Prefs.set(BOOLEANS, null);
		Prefs.set(SNAP_XY, null);
		Prefs.set(SNAP_Z, null);
		Prefs.set(FILLWIN_LOC, null);
		Prefs.set(PATHWIN_LOC, null);
		Prefs.set(FILTERED_IMG_PATH, null);
		Prefs.set(NEXT_IMG_FILTER_KEY, null);
		Prefs.set(WORKSPACE_KEY, null);
		Prefs.set(FIRST_RUN_KEY, null);
		setLookAndFeel(null);
		setThreads(0);
		clearBvvPrefs();
		wipeSessionPrefs();
		Prefs.set(VERSION_CHECK, SNTUtils.VERSION);
		Prefs.savePreferences();
		SNTUtils.getContext().getService(PrefService.class).clear(SNTPrefs.class);
		selectedColor = DEFAULT_SELECTED_COLOR;
		deselectedColor = DEFAULT_DESELECTED_COLOR;
	}

	public static String getDefaultLookAndFeel() {
		// If Fiji is using FlatLaf (default of v430 is light) used that as default, otherwise use System L&F
		final LookAndFeel currentLaf = GraphicsEnvironment.isHeadless() ? null : UIManager.getLookAndFeel();
		return (currentLaf instanceof FlatLaf && !((FlatLaf) currentLaf).isDark()) ? currentLaf.getName()
				: GuiUtils.LAF.LAF_DEFAULT;
	}

	private static void clearLegacyPrefs() {
		Prefs.set("tracing.snt.lastdir", null);
		Prefs.set("tracing.Simple_Neurite_Tracer.drawDiametersXY", null);
		Prefs.set("tracing.SWCImportOptionsDialog.xOffset", null);
		Prefs.set("tracing.SWCImportOptionsDialog.yOffset", null);
		Prefs.set("tracing.SWCImportOptionsDialog.zOffset", null);
		Prefs.set("tracing.SWCImportOptionsDialog.xScale", null);
		Prefs.set("tracing.SWCImportOptionsDialog.yScale", null);
		Prefs.set("tracing.SWCImportOptionsDialog.zScale", null);
		Prefs.set("tracing.SWCImportOptionsDialog.applyOffset", null);
		Prefs.set("tracing.SWCImportOptionsDialog.applyScale", null);
		Prefs.set("tracing.SWCImportOptionsDialog.ignoreCalibration", null);
		Prefs.set("tracing.SWCImportOptionsDialog.replaceExistingPaths", null);
	}

	public void setRecentDir(final File file) {
		if (file != null && !file.isDirectory())
			recentDir = file.getParentFile();
		else
			recentDir = file;
	}

	public File getRecentDir() {
		if (recentDir == null && snt.accessToValidImageData()) {
			try {
				final FileInfo fInfo = snt.getImagePlus().getOriginalFileInfo();
				recentDir = new File(fInfo.directory);
			} catch (final NullPointerException npe) {
				// ignored;
			}
		}
		return lastKnownDir();
	}

	public File getWorkspaceDir() {
		if (workspaceDirectory == null || !workspaceDirectory.isDirectory()) {
			final String saved = get(WORKSPACE_KEY, null);
			if (saved != null) {
				final File f = new File(saved);
				if (f.isDirectory())
					workspaceDirectory = f;
			}
			if (workspaceDirectory == null) {
				setWorkspaceDir(null); // reset to default location
			}
		}
		return workspaceDirectory;
	}

	public void setWorkspaceDir(final File dir) {
		if (dir == null ) {
			workspaceDirectory = new File(System.getProperty("user.home"), "SNT_workspace");
		} else if (!dir.isDirectory()) {
			throw new IllegalArgumentException("Not a directory: " + dir);
		} else {
			this.workspaceDirectory = dir;
		}
		set(WORKSPACE_KEY, workspaceDirectory.getAbsolutePath());
	}

	/**
	 * Returns the backup directory, or null if workspace doesn't exist.
	 * Does NOT create directories.
	 */
	public File getBackupDir() {
		if (!getWorkspaceDir().exists()) {
			return null;
		}
		final File result = new File(workspaceDirectory, "snt_backups");
		result.mkdirs();
		return result;
	}

	/**
	 * Creates workspace directory if it doesn't exist.
	 * @return true if directory exists or was created successfully
	 */
	public boolean ensureWorkspaceExists() {
		if (workspaceDirectory.exists()) return true;
		return workspaceDirectory.mkdirs();
	}

	/**
	 * @return true if workspace directory exists and has write permissions.
	 */
	public boolean workspaceIsValid() {
		final File ws = getWorkspaceDir();
		return ws != null && ws.exists() && ws.canWrite();
	}

	/**
	 * Returns the directory of the saved tip detection parameters, or null if workspace doesn't exist.
	 */
	public File getTipDetectionDir() {
		if (!getWorkspaceDir().exists()) {
			return null;
		}
		final File result = new File(workspaceDirectory, "tip-detection");
		result.mkdirs();
		return result;
	}

	/**
	 * Returns the sessions directory, or null if workspace doesn't exist.
	 * Does NOT create directories.
	 */
	public File getSessionsDir() {
		if (!getWorkspaceDir().exists()) {
			return null;
		}
		final File result = new File(workspaceDirectory, "sessions");
		result.mkdirs();
		return result;
	}

	public static File lastKnownDir() {
		if (recentDir == null) {
			try {
				recentDir = new File(ij.io.OpenDialog.getDefaultDirectory());
			} catch (final Exception ignored) {
				// do nothing
			}
		}
		if (recentDir == null) {
			recentDir = new File(System.getProperty("user.home"));
		}
		return recentDir;
	}

	public static void setLastKnownDir(final File file) {
		if (file != null) {
			recentDir = (file.isDirectory()) ? file : file.getParentFile();
		}
	}

	/**
	 * Returns the list of filename suffixes used to identify images when navigating
	 * to the next/previous image in a folder (see {@link SNTUI}). Matching is
	 * case-insensitive and applied to the end of the filename (i.e., {@code endsWith}).
	 * Suffixes may include a leading dot (e.g., {@code ".tif"}) or a partial filename
	 * suffix (e.g., {@code "_max.tif"}).
	 * @return a non-null, non-empty list of suffixes; defaults to
	 *         {@code [".tif", ".tiff"]} if no preference has been set
	 */
	public List<String> getNextImgExtensions() {
		final String extString = get(NEXT_IMG_FILTER_KEY, ".tif,.tiff");
		return List.of(extString.split("[,\\s]+"));
	}

	/**
	 * Sets the list of filename suffixes used to identify images when navigating
	 * to the next/previous image in a folder. Null, blank, and empty entries are
	 * silently ignored. If the resulting cleaned list is empty or {@code null} is
	 * passed, the preference is cleared and the default ({@code [".tif", ".tiff"]})
	 * will be used on the next call to {@link #getNextImgExtensions()}.
	 *
	 * @param extensions the list of suffixes to store (e.g., {@code [".tif", ".png"]});
	 *                   may be {@code null} to reset to defaults
	 * @see #getNextImgExtensions()
	 */
	public void setNextImgExtensions(final List<String> extensions) {
		if (extensions == null || extensions.isEmpty()) {
			set(NEXT_IMG_FILTER_KEY, null);
			return;
		}
		final List<String> cleaned = extensions.stream().filter(s -> s != null && !s.isBlank()).toList();
		set(NEXT_IMG_FILTER_KEY, cleaned.isEmpty() ? null : String.join(",", cleaned));
	}

	/**
	 * Convenience method for setting filename suffixes from a comma-separated string.
	 * Whitespace around entries is trimmed and blank entries are ignored. Delegates to
	 * {@link #setNextImgExtensions(List)}.
	 *
	 * @param csvString a comma-separated string of filename suffixes
	 *                  (e.g., {@code ".tif, .tiff, .png"}); may be {@code null}
	 *                  or empty to reset to defaults
	 * @see #setNextImgExtensions(List)
	 */
	public void setNextImgExtensions(final String csvString) {
		if (csvString == null || csvString.isBlank()) {
			setNextImgExtensions((List<String>) null);
			return;
		}
		setNextImgExtensions(Arrays.asList(csvString.split("[,\\s]+")));
	}

	/**
	 * @return whether {@link SNT#buildMaterializedCrop(sc.fiji.snt.util.BoundingBox)} should attempt the
	 *         faster, single-copy {@link sc.fiji.snt.util.ImgUtils#raiToImpFast} path before falling back to
	 *         {@link sc.fiji.snt.util.ImgUtils#raiToImp}+{@link ij.ImagePlus#duplicate()}.
	 *         Default: {@code true}.
	 */
	public boolean isFastCropMaterializationEnabled() {
		return getBoolean(FAST_CROP_MATERIALIZATION_KEY, true);
	}

	/** @param enable see {@link #isFastCropMaterializationEnabled()} */
	public void setFastCropMaterialization(final boolean enable) {
		set(FAST_CROP_MATERIALIZATION_KEY, enable);
	}

	public boolean getDisplayCustomPathColors() {
		return displayCustomPathColors;
	}

	public void setDisplayCustomPathColors(final boolean displayCustomPathColors) {
		this.displayCustomPathColors = displayCustomPathColors;
		if (snt.getUI() != null && snt.getUI().bvvSNT != null) {
			snt.getUI().bvvSNT.getRenderingOptions().displayCustomPathColors = displayCustomPathColors;
			snt.getUI().bvvSNT.syncPathManagerList();
		}
		if (snt.getUI() != null && snt.getUI().bdvSNT != null) {
			snt.getUI().bdvSNT.getRenderingOptions().displayCustomPathColors = displayCustomPathColors;
			snt.getUI().bdvSNT.syncPathManagerList();
		}
	}

	public boolean getRequireShiftToFork() {
		return requireShiftToFork;
	}

	public void setRequireShiftToFork(final boolean requireShiftToFork) {
		this.requireShiftToFork = requireShiftToFork;
		if (snt.getUI() != null && snt.getUI().bvvSNT != null) {
			snt.getUI().bvvSNT.getRenderingOptions().requireShiftToFork = requireShiftToFork;
		}
		if (snt.getUI() != null && snt.getUI().bdvSNT != null) {
			snt.getUI().bdvSNT.getRenderingOptions().requireShiftToFork = requireShiftToFork;
		}
	}

	public boolean getAutoSelectionOfFinishedPath() {
		return activateFinishedPath;
	}

	public void setAutoSelectionOfFinishedPath(final boolean activateFinishedPath) {
		this.activateFinishedPath = activateFinishedPath;
		if (snt.getUI() != null && snt.getUI().bvvSNT != null) {
			snt.getUI().bvvSNT.getRenderingOptions().activateFinishedPath = activateFinishedPath;
		}
		if (snt.getUI() != null && snt.getUI().bdvSNT != null) {
			snt.getUI().bdvSNT.getRenderingOptions().activateFinishedPath = activateFinishedPath;
		}
	}

	public void setScrollDiameterEnabled(final boolean enable) {
		scrollDiameter = enable;
	}

	public boolean isScrollDiameterEnabled() {
		return scrollDiameter;
	}

	public void setCanvasAutoActivation(final boolean enable) {
		autoCanvasActivation = enable;
	}

	public boolean isCanvasAutoActivationEnabled() {
		return autoCanvasActivation;
	}

	public static Color selectedPathColor() {
		return selectedColor;
    }

	public static Color deselectedPathColor() {
		return deselectedColor;
	}

	public static void setSelectedPathColor(final Color color) {
		selectedColor = (color == null) ? DEFAULT_SELECTED_COLOR : color;
	}

	public static void setDeselectedPathColor(final Color color) {
		deselectedColor = (color == null) ? DEFAULT_DESELECTED_COLOR : color;
	}

	/**
	 * Saves a key/value pair in persistent storage.
	 *
	 * @param c     The class with which the key/value pair is associated.
	 * @param key   The key where the value should be stored.
	 * @param value The value to store.
	 * @see #get(Class, String, String)
	 */
	public static void put(final Class<?> c, final String key, final String value) {
		service().put(c, key, value);
	}

	/**
	 * Gets a persisted key as a {@link String}.
	 *
	 * @param c            The class with which the key is associated.
	 * @param key          The key to retrieve.
	 * @param defaultValue The value to return if the key is not present.
	 * @return The value of the key as a {@link String}.
	 */
	public static String get(final Class<?> c, final String key, final String defaultValue) {
		return service().get(c, key, defaultValue);
	}

	/**
	 * Saves a key/value pair in persistent storage.
	 *
	 * @param c     The class with which the key/value pair is associated.
	 * @param key   The key where the value should be stored.
	 * @param value The value to store.
	 * @see #getBoolean(Class, String, boolean)
	 */
	public static void put(final Class<?> c, final String key, final boolean value) {
		service().put(c, key, value);
	}

	/**
	 * Gets a persisted key as a {@code boolean}.
	 *
	 * @param c            The class with which the key is associated.
	 * @param key          The key to retrieve.
	 * @param defaultValue The value to return if the key is not present.
	 * @return The value of the key as a {@code boolean}.
	 */
	public static boolean getBoolean(final Class<?> c, final String key, final boolean defaultValue) {
		return service().getBoolean(c, key, defaultValue);
	}

	private static PrefService service() {
		if (prefService == null) prefService = SNTUtils.getContext().getService(PrefService.class);
		return prefService;
	}

}
