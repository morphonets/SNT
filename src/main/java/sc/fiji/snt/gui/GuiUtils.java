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

import com.formdev.flatlaf.*;
import com.formdev.flatlaf.extras.FlatSVGIcon;
import com.formdev.flatlaf.icons.FlatClearIcon;
import com.formdev.flatlaf.ui.FlatLineBorder;
import com.formdev.flatlaf.util.Animator;
import com.formdev.flatlaf.util.SystemFileChooser;
import com.formdev.flatlaf.util.UIScale;
import com.jidesoft.plaf.LookAndFeelFactory;
import com.jidesoft.popup.JidePopup;
import com.jidesoft.swing.Searchable;
import com.jidesoft.swing.TableSearchable;
import com.jidesoft.swing.event.SearchableEvent;
import com.jidesoft.utils.ProductNames;
import ij.gui.PlotWindow;
import org.apache.commons.lang3.StringUtils;
import org.scijava.command.CommandService;
import org.scijava.log.LogLevel;
import org.scijava.ui.DialogPrompt.Result;
import org.scijava.ui.UIService;
import org.scijava.ui.console.ConsolePane;
import org.scijava.ui.swing.SwingDialog;
import org.scijava.util.ColorRGB;
import org.scijava.util.PlatformUtils;
import org.scijava.util.Types;
import sc.fiji.snt.SNTPrefs;
import sc.fiji.snt.SNTUtils;
import sc.fiji.snt.analysis.SNTChart;
import sc.fiji.snt.analysis.SNTTable;
import sc.fiji.snt.analysis.sholl.gui.ShollPlot;
import sc.fiji.snt.gui.IconFactory.GLYPH;
import sc.fiji.snt.gui.cmds.PrefsCmd;
import sc.fiji.snt.util.BigDataUtils;
import sc.fiji.snt.util.UpdateChecker;
import sc.fiji.snt.util.GLUtils;
import sc.fiji.snt.util.ImpUtils;
import sc.fiji.snt.util.Integration;
import sc.fiji.snt.util.SNTColor;
import sc.fiji.snt.util.SNTPoint;
import sc.fiji.snt.util.SNTDoctor;

import javax.swing.*;
import javax.swing.Timer;
import javax.swing.JSpinner.DefaultEditor;
import javax.swing.border.EmptyBorder;
import javax.swing.colorchooser.AbstractColorChooserPanel;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.event.HyperlinkEvent;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.text.NumberFormatter;
import javax.swing.text.Position;
import javax.swing.text.html.HTMLEditorKit;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.TreeNode;
import javax.swing.tree.TreePath;
import java.awt.*;
import java.awt.datatransfer.*;
import java.awt.event.*;
import java.awt.font.FontRenderContext;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.DecimalFormat;
import java.text.NumberFormat;
import java.text.ParseException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.IntPredicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** Misc. utilities for SNT's GUI. */
public class GuiUtils {

	private static final int DEFAULT_TEMP_MSG_TIMEOUT = 2500;
	private Component parent;
	private boolean popupExceptionTriggered;
	private static JColorChooser colorChooser;
	private JidePopup popup;
	// Process-wide (not per-GuiUtils-instance) notification queue: GuiUtils instances are created ad hoc all over
	// the codebase, often as one-off objects tied to some specific parent window/dialog rather than the "main"
	// SNTUI's own guiUtils field, so a per-instance queue would silently strand notices queued from any of those.
	// SNT itself already behaves as an app-wide singleton whenever an SNTUI exists (see the SNTUtils.getInstance()
	// guard in BigDataLoaderCmd), so a single static queue matches the app's actual architecture
	private static final List<Notices.PendingNotice> pendingNotices = new CopyOnWriteArrayList<>();
	private static volatile Runnable notificationsListener;

	/**
	 * Hard cap on the number of queued notices. A guard against a script/loop (e.g., a runaway PySNT script
	 * hitting {@code SNTUtils.error()}/{@code warn()} repeatedly) flooding the queue: once reached, the oldest
	 * notice is dropped to make room for the new one, so the queue -- and the popup listing it -- stays bounded
	 * no matter how many notices are queued over a session
	 */
	private static final int MAX_PENDING_NOTICES = 50;

	public GuiUtils(final Component parent) {
		setParent(parent);
	}

	/**
	 * Create a new GuiUtils instance using active (focused) window as parent.
	 */
	public GuiUtils() {
		setParentToActiveWindow();
	}

	public void setParentToActiveWindow() {
		setParent(Windows.getActiveWindow());
	}

	public void setParent(final Component parent) {
		if (parent == null) {
			this.parent = null;
		} else {
			this.parent = (parent instanceof Container) ? parent : parent.getParent();
		}
	}

	public void error(final String msg) {
		error(msg, "SNT v" + SNTUtils.VERSION);
	}

	public void error(final String msg, final String title) {
		centeredDialog(msg, title, JOptionPane.ERROR_MESSAGE);
	}

	/**
	 * Displays an error dialog for a failure, and logs its stack trace. Wrappers (e.g., {@link ExecutionException}) are
	 * unwrapped. A hint to (re)install dependencies is added if the failure is caused by a missing class.
	 *
	 * @param throwable the failure
	 */
	public void error(final Throwable throwable) {
		final Throwable cause = (throwable instanceof ExecutionException && throwable.getCause() != null)
				? throwable.getCause()
				: throwable;
		if (cause instanceof OutOfMemoryError) {
			error(SNTUtils.reportOutOfMemory("completing the operation",
					"Try a smaller input or allocate more memory to Java", cause, false));
			return;
		}
		String msg = describeFailure(cause);
		msg = msg.substring(0, 1).toUpperCase() + msg.substring(1);
		SNTUtils.error(msg, cause, false); // dialog below surfaces it already
		msg = "Unfortunately an error occurred: <i>" + msg.replace("<", "&lt;").replace(">", "&gt;") + "</i>.";
		if (isMissingClass(cause)) {
			msg += "<br>Some files may be missing. Please use the updater to (re)install any missing files.";
		}
		error(msg + " " + consoleHint() + ".");
	}

	/**
	 * Checks if a failure is due to a missing class. Also recognizes bare class paths as messages, since wrappers may
	 * stringify their cause.
	 *
	 * @param throwable the failure
	 * @return true if the failure (or any of its causes) is a missing class
	 */
	public static boolean isMissingClass(final Throwable throwable) {
		for (Throwable t = throwable; t != null; t = t.getCause()) {
			if (t instanceof NoClassDefFoundError || t instanceof ClassNotFoundException) return true;
		}
		return looksLikeClassPath(rootCause(throwable).getMessage());
	}

	/**
	 * Gets a concise description of a failure: the message of its root cause, prefixed by "Missing class: " if applicable.
	 *
	 * @param throwable the failure
	 * @return the description, never empty
	 */
	public static String describeFailure(final Throwable throwable) {
		final Throwable root = rootCause(throwable);
		String msg = root.getMessage();
		if (msg == null || msg.isBlank()) msg = root.getClass().getSimpleName();
		msg = msg.replaceFirst("^.*NoClassDefFoundError: ", "");
		return (isMissingClass(throwable)) ? "Missing class: " + msg : msg;
	}

	private static Throwable rootCause(final Throwable throwable) {
		Throwable root = throwable;
		while (root.getCause() != null && root.getCause() != root) root = root.getCause();
		return root;
	}

	private static boolean looksLikeClassPath(final String msg) {
		return msg != null && msg.matches("[\\w$]+([/.][\\w$]+)*/[\\w$]+");
	}

	/**
	 * Gets a short pointer to the Console, for use in error messages. The hint
	 * refers to SNT's View menu when SNT's UI is available, and to Fiji's own
	 * command otherwise.
	 *
	 * @return the hint, without trailing period
	 */
	public static String consoleHint() {
		final var snt = SNTUtils.getInstance();
		return (snt != null && snt.getUI() != null) ? "See View>Toggle Fiji Console for details"
				: "See Window>Console for details";
	}

	public void warning(final String msg) {
		centeredDialog(msg, "SNT v" + SNTUtils.VERSION, JOptionPane.WARNING_MESSAGE);
	}

	public static void notifyIfNewVersion(final int msDelayBeforeShow) {
		final Timer timer = new Timer(msDelayBeforeShow, e -> {
			if (SNTPrefs.firstRunAfterUpdate()) {
				final String s = """
						<HTML>
						&nbsp;<b>SNT was updated: Click here to find out what is new!</b>
						<br>&nbsp;Tip: You may want to run <i>File › Reset and Restart...</i> to clear outdated settings.
						""";
				Notices.queueNotice(s, MenuItems.releaseNotesURL(), null);
			}
		});
		timer.setRepeats(false);
		timer.start();
	}

	/**
	 * Checks for available SNT updates in the background by querying the
	 * Neuroanatomy update site. If the site's content is newer than the local
	 * installation, a notification is displayed suggesting the user run the Fiji
	 * updater. Respects the Fiji updater's own preferences (e.g., "never remind
	 * me", "remind me later") and fails silently on any error (network, missing
	 * updater, etc.).
	 *
	 * @param msDelayBeforeCheck delay in ms before the background check starts
	 */
	public static void notifyIfOldVersion(final int msDelayBeforeCheck) {
		final Timer timer = new Timer(msDelayBeforeCheck, e -> {
			new Thread(() -> {
				try {
					// Abort early if the updater's own checks indicate we shouldn't proceed
					final net.imagej.updater.UpToDate.Result preCheck = net.imagej.updater.UpToDate.check();
					switch (preCheck) {
						case CHECK_TURNED_OFF, REMIND_LATER, OFFLINE, DEVELOPER,
						     UPDATES_MANAGED_DIFFERENTLY -> {
							return;
						}
						default -> {
						} // UP_TO_DATE, UPDATEABLE, etc.: proceed with targeted check
					}
					// Now check the Neuroanatomy update site specifically
					final java.io.File ijRoot = UpdateChecker.baseDirectory();
					if (ijRoot != null && Boolean.TRUE.equals(UpdateChecker.isSNTSiteNewer(ijRoot))) {
						SwingUtilities.invokeLater(() -> {
							final String s = """
									<HTML>
									&nbsp;<b>A newer version of SNT seems to be available!</b>
									<br>&nbsp;Run the Fiji updater (<i>Help › Update...</i>) to get it.
									""";
							Notices.queueNotice(s, MenuItems.releaseNotesURL(), null);
						});
					}
				} catch (final Throwable ignored) {
					// Network errors, missing updater, etc.: fail silently
				}
			}, "SNT-Update-Check").start();
		});
		timer.setRepeats(false);
		timer.start();
	}

	private JidePopup showNotification(final JLabel msg, final boolean disposeOnClick, final int displayDuration) {
		final JidePopup popup = assembleNotification(msg, disposeOnClick, displayDuration);
		popup.DISTANCE_TO_SCREEN_BORDER = 100; // workaround dock on the left side on macOS
		SwingUtilities.invokeLater(() -> {
			if (parent != null) {
				popup.showPopup(SwingConstants.SOUTH_WEST, parent);
			} else {
				Rectangle screenBounds = GraphicsEnvironment.getLocalGraphicsEnvironment()
						.getDefaultScreenDevice().getDefaultConfiguration().getBounds();
				int margin = 20;
				int x = screenBounds.x + screenBounds.width - popup.getPreferredSize().width - margin;
				int y = screenBounds.y + margin;
				popup.showPopup(x, y);
			}
		});
		return popup;
	}

	private JidePopup assembleNotification(final JLabel msg, final boolean disposeOnClick, final int displayDuration) {
		final JidePopup popup = new JidePopup();
		popup.setOwner(parent);
		popup.setAttachable(false);
		popup.setMovable(true);
		popup.setReturnFocusToOwner(true);
		popup.setTransient(false);
		popup.setResizable(false);
		popup.setDefaultMoveOperation(JidePopup.DO_NOTHING_ON_MOVED);
		popup.setTimeout(displayDuration > 0 ? displayDuration : 180000); // 3 minutes
		popup.setFocusable(false);
		popup.setEnsureInOneScreen(true);

		final JButton button = new JButton(new FlatClearIcon());
		Buttons.makeBorderless(button);
		button.addActionListener(ae -> popup.hidePopup());
		popup.addExcludedComponent(button);

		final JPanel panel = new JPanel(new BorderLayout(8, 0));
		applyRoundCorners(panel);
		panel.add(msg, BorderLayout.CENTER);
		panel.add(button, BorderLayout.EAST);
		popup.add(panel);

		if (disposeOnClick) {
			msg.addMouseListener(new MouseAdapter() {
				@Override
				public void mouseClicked(MouseEvent e) {
					popup.hidePopupImmediately();
				}
			});
		}
		return popup;
	}

	public static void applyRoundCorners(final JComponent component) {
		component.putClientProperty(FlatClientProperties.STYLE, //
				"[light]background: tint(@background,50%);" //
						+ "[dark]background: shade(@background,15%);" //
						+ "[light]border: 16,16,16,16,shade(@background,10%),,8;" //
						+ "[dark]border: 16,16,16,16,tint(@background,10%),,8");
	}

	/**
	 * Displays a message over the window this instance is attached to, without opening another window or taking
	 * focus: the message is painted on the window's glass pane, which lets mouse events through. Meant for
	 * long-running operations, as a replacement for {@link #floatingMsg(String, boolean)}.
	 *
	 * @param msg the message. Use {@code \n} for line breaks
	 * @return a handle to update the message or remove the overlay
	 * @see Overlay
	 */
	public Overlay overlayMsg(final String msg) {
		return overlayMsg(msg, null, 1.2f);
	}

	/**
	 * Displays a message over a component. See {@link #overlayMsg(String)}.
	 *
	 * @param msg    the message
	 * @param target the component to be veiled (e.g., a scroll pane), or null to veil the whole window
	 * @return a handle to update the message or remove the overlay
	 */
	public Overlay overlayMsg(final String msg, final JComponent target) {
		return overlayMsg(msg, target, 1.2f);
	}

	/**
	 * Displays a message over a component. See {@link #overlayMsg(String)}.
	 *
	 * @param msg       the message
	 * @param target    the component to be veiled (e.g., a scroll pane), or null to veil the whole window
	 * @param fontScale the size of the message relative to the default font (1: default size)
	 * @return a handle to update the message or remove the overlay
	 */
	public Overlay overlayMsg(final String msg, final JComponent target, final float fontScale) {
		final Component anchor = (target != null) ? target : parent;
		final JRootPane root = (anchor == null) ? null : SwingUtilities.getRootPane(anchor);
		return (root == null) ? new Overlay(floatingMsg(msg, false)) : new Overlay(root, target, msg, fontScale);
	}

	public JDialog floatingMsg(final String msg, final boolean autodismiss) {
		final JDialog dialog = new FloatingDialog(msg);
		if (autodismiss) Windows.setAutoDismiss(dialog);
		makeVisible(dialog, false);
		return dialog;
	}

	public void tempMsg(final String msg) {
		tempMsg(msg, -1);
	}

	public void tempMsg(final String msg, final int location) {
		tempMsg(msg, location, DEFAULT_TEMP_MSG_TIMEOUT);
	}

	/**
	 * Displays a transient, non-modal message over the parent window.
	 *
	 * @param msg           the message
	 * @param location      a {@link SwingConstants} position relative to the parent (e.g.,
	 *                      {@link SwingConstants#CENTER}), or a negative value for the default (bottom left)
	 * @param timeoutMillis how long the message remains visible, in milliseconds
	 */
	public void tempMsg(final String msg, final int location, final int timeoutMillis) {
		SwingUtilities.invokeLater(() -> {
			try {
				if (popup != null && popup.isVisible())
					popup.hidePopupImmediately();
				popup = getPopup(msg, timeoutMillis);
				popup.showPopup((location < 0) ? SwingConstants.SOUTH_WEST : location, parent);
			} catch (final Error ignored) {
				if (!popupExceptionTriggered) {
					errorPrompt("<HTML><body><div style='width:500;'>Notification mechanism "
							+ "failed when notifying of:<br>\"<i>"+ msg +"</i>\".<br>"
							+ "All future notifications will be displayed in Console.");
					popupExceptionTriggered = true;
				}
				if (msg.startsWith("<")) { //HTML formatted
					// https://stackoverflow.com/a/3608319
					String cleanedMsg = msg.replaceAll("(?s)<[^>]*>(\\s*<[^>]*>)*", " ");
					cleanedMsg = cleanedMsg.replace("&amp;", "&");
					System.out.println("[INFO] [SNT] " + cleanedMsg.trim());
				} else {
					System.out.println("[INFO] [SNT] " + msg);
				}
			}
		});
	}

	public static boolean isLegacy3DViewerAvailable() {
		return Types.load("ij3d.Image3DUniverse") != null;
	}

	/**
	 * Holder for the Markdown-emphasis patterns used by {@link Text#markdownToHtml(String)}. The four {@link Pattern}
	 * compile calls only happen when {@link Text#markdownToHtml(String)} is actually invoked.
	 */
	private static final class MarkdownPatterns {
		/** **bold** (double-asterisk emphasis) */
		private static final Pattern BOLD_STAR = Pattern.compile("\\*\\*(.+?)\\*\\*");
		/** __bold__ (double-underscore emphasis) */
		private static final Pattern BOLD_UNDERSCORE = Pattern.compile("__(.+?)__");
		/** *italic* (single-asterisk emphasis) */
		private static final Pattern ITALIC_STAR = Pattern.compile("\\*(.+?)\\*");
		/**
		 * _italic_ (single-underscore emphasis), requiring a non-word character (or start/end of string) on
		 * either side, so that intraword underscores (e.g., in {@code my_file_name.txt} or
		 * {@code some_variable}) are left untouched
		 */
		private static final Pattern ITALIC_UNDERSCORE = Pattern.compile("(?<!\\w)_(.+?)_(?!\\w)");
	}

	/**
	 * Displays a floating notification in the upper corner of the active screen.
	 *
	 * @param msg the message to be displayed. May include a minimal subset of Markdown for emphasis:
	 *            {@code **bold**}/{@code __bold__} and {@code *italic*}/{@code _italic_} see
	 *            {@link Text#markdownToHtml(String)}. Anything else, including literal '&lt;'/'&gt;'/'&amp;', is
	 *            treated as plain text.
	 * @see #notify(String, int)
	 */
	public static void notify(final String msg) {
		notify(msg, 0);
	}

	/**
	 * Displays a floating notification in the upper corner of the active screen.
	 *
	 * @param msg               the message to be displayed. May include a minimal subset of Markdown for emphasis:
	 *                          {@code **bold**}/{@code __bold__} and {@code *italic*}/{@code _italic_} see
	 *                          {@link Text#markdownToHtml(String)}. Anything else, including literal '&lt;'/'&gt;'/'&amp;', is
	 *                          treated as plain text.
	 * @param msDelayBeforeShow the amount (in ms) of time before notification should be displayed
	 */
	public static void notify(final String msg, final int msDelayBeforeShow) {
		final GuiUtils guiUtils = new GuiUtils(null);
		final Timer timer = new Timer(msDelayBeforeShow, e -> {
			Toolkit.getDefaultToolkit().beep(); // System beep
			final String finalMsg = Text.markdownToHtml(msg);
			final JidePopup toast = guiUtils.showNotification(new JLabel(Text.wrapHtml(finalMsg)), true, -1);
			if (SNTUtils.getInstance() != null) {
				final String datedMsg = String.format("%s (%s)", finalMsg, getTimeStamp());
				Notices.queueNotice(Text.wrapHtml(datedMsg), null, toast::hidePopupImmediately);
			}
		});
		timer.setRepeats(false);
		timer.start();
	}

	public static String getTimeStamp() {
		return LocalDateTime.now().format(DateTimeFormatter.ofPattern("EEE dd MMM yyyy, HH:mm:ss"));
	}

	private JidePopup getPopup(final String msg, final int timeoutMillis) {
		final JLabel label = getLabel(msg);
		final int mrgn = (int) (uiFontSize()/4);
		label.setBorder(BorderFactory.createEmptyBorder(mrgn, mrgn, mrgn, mrgn));
		//label.setHorizontalAlignment(SwingConstants.CENTER);
		final JidePopup popup = new JidePopup();
		popup.add(label);
		if (parent != null) {
			popup.setOwner(parent);
			popup.setMaximumSize(parent.getSize());
		}
		popup.setFocusable(false);
		popup.setReturnFocusToOwner(true);
		popup.setTransient(true);
		popup.setMovable(false);
		popup.setDefaultMoveOperation(JidePopup.HIDE_ON_MOVED);
		popup.setEnsureInOneScreen(true);
		popup.setTimeout(timeoutMillis);
		return popup;
	}

	public int yesNoDialog(final String msg, final String title, final String yesButtonLabel, final String noButtonLabel) {
		return yesNoDialog(new Object[] { getLabel(msg) }, title, new String[] {yesButtonLabel, noButtonLabel});
	}

	public int yesNoDialog(final String msg, final String title) {
		return yesNoDialog(new Object[] { getLabel(msg) }, title, null);
	}

	public Result yesNoPrompt(final String message, final String title) {
		final int result = yesNoDialog(message, (title == null) ? SNTUtils.getReadableVersion() : title);
		return switch (result) {
			case JOptionPane.YES_OPTION -> Result.YES_OPTION;
			case JOptionPane.NO_OPTION -> Result.NO_OPTION;
			case JOptionPane.CANCEL_OPTION -> Result.CANCEL_OPTION;
			default -> Result.CLOSED_OPTION;
		};
	}

	private int yesNoDialog(final Object[] components, final String title, final String[] buttonLabels) {
		return yesNoDialog(components, title, buttonLabels, JOptionPane.QUESTION_MESSAGE);
	}

	private int yesNoDialog(final Object[] components, final String title, final String[] buttonLabels, final int icon) {
		final JOptionPane optionPane = new JOptionPane(components, icon,
				JOptionPane.YES_NO_OPTION, null, buttonLabels, (buttonLabels==null) ? null : buttonLabels[0]);
		final JDialog d = optionPane.createDialog(parent, title);
		makeVisible(d, true);
		d.dispose();
		final Object result = optionPane.getValue();
		if (result instanceof Integer) {
			return (Integer) result;
		} else if (buttonLabels != null && result instanceof String) {
			return result.equals(buttonLabels[0]) ? JOptionPane.YES_OPTION : JOptionPane.NO_OPTION;
		} else {
			return SwingDialog.UNKNOWN_OPTION;
		}
	}

	private void makeVisible(final JDialog dialog, final boolean forceBringToFront) {
		// work around a bug in openjdk and macOS in which prompts
		// are not frontmost if the component hierarchy is > 3
		if (forceBringToFront && PlatformUtils.isMac()) {
			dialog.setAlwaysOnTop(true);
		}
		dialog.setVisible(true);
		dialog.toFront();
		dialog.requestFocus();
		if (forceBringToFront && PlatformUtils.isMac()) {
			dialog.setAlwaysOnTop(false);
		}
	}

	public boolean getConfirmation(final String msg, final String title) {
		return (yesNoDialog(msg, title) == JOptionPane.YES_OPTION);
	}

	public void error(final String msg, final String title, final String helpURI) {
		final JOptionPane optionPane = new JOptionPane(getLabel(msg), JOptionPane.ERROR_MESSAGE,
				JOptionPane.YES_NO_OPTION, null, new String[] { "Online Help", "OK" });
		final JDialog d = optionPane.createDialog(parent, title);
		makeVisible(d, true);
		d.dispose();
		if ("Online Help".equals(optionPane.getValue()))
			openURL(helpURI);
	}

	public boolean getConfirmation(final String msg, final String title, final String yesLabel, final String noLabel) {
		final Boolean result = getConfirmation2(msg, title, yesLabel, noLabel);
		return result != null && result;
	}

	public Boolean getConfirmation2(final String msg, final String title, final String yesLabel, final String noLabel) {
		final int result = yesNoDialog(msg, title, yesLabel, noLabel);
		if (result == SwingDialog.UNKNOWN_OPTION)
			return null;
		return result == JOptionPane.YES_OPTION;
	}

	public String getChoice(final String message, final String title, final String[] choices,
							final String defaultChoice) {
		return (String) JOptionPane.showInputDialog(parent, //
				getWrappedText(new JLabel(), message), title, JOptionPane.QUESTION_MESSAGE, null, choices,
				(defaultChoice == null) ? choices[0] : defaultChoice);
	}

	/**
	 * Like {@link #getChoice(String, String, String[], String)}, but the choices are shown as buttons and the prompt
	 * races a background {@code task}: if it completes before the user picks a button, the dialog is dismissed
	 * automatically/ Useful for "this is taking a while, keep waiting / open as-is / abort?" prompts wrapped around
	 * slow network fetches/
	 *
	 * @param message       the prompt message
	 * @param title         the dialog title
	 * @param choices       the button labels, shown in order
	 * @param defaultChoice the button focused by default, or {@code null} for {@code choices[0]}
	 * @param task          the background task racing the prompt
	 * @return the label of the button the user clicked, or {@link Optional#empty()} if {@code task}
	 * completed on its own (or the dialog was closed without a button click) before the user answered
	 * @throws InterruptedException if the calling thread is interrupted while waiting
	 */
	public Optional<String> getChoiceRaceable(final String message, final String title, final String[] choices,
											  final String defaultChoice, final Future<?> task) throws InterruptedException {

		final JOptionPane optionPane = new JOptionPane(getLabel(message),
				JOptionPane.QUESTION_MESSAGE, JOptionPane.DEFAULT_OPTION, null, choices,
				(defaultChoice == null) ? choices[0] : defaultChoice);
		final JDialog dialog = optionPane.createDialog(parent, title);

		// Watches the background task. If it finishes before the user answers, dismiss the dialog as if no button had
		// been pressed, so the caller can treat that the same as a timed-out wait that happened to resolve itself while
		// nobody was there to answer
		final Thread watcher = new Thread(() -> {
			try {
				task.get();
				SwingUtilities.invokeLater(dialog::dispose);
			} catch (final InterruptedException ignored) {
				// user answered first; see the finally block below
			} catch (final ExecutionException | CancellationException ignored) {
				// task failed or was canceled elsewhere; leave the prompt up for the user to decide
			}
		}, "GuiUtils-race-watcher");
		watcher.setDaemon(true);
		watcher.start();

		try {
			makeVisible(dialog, true);
		} finally {
			watcher.interrupt();
		}
		dialog.dispose();

		final Object result = optionPane.getValue();
		return (result instanceof String s) ? Optional.of(s) : Optional.empty();
	}

	public String[] getTwoChoices(final String title,
								  final String choice1Label, final String[] choices1, final String defaultChoice1,
								  final String choice2Label, final String[] choices2,  final String defaultChoice2) {
		final JComboBox<String> combo1 = new JComboBox<>(choices1);
		final JComboBox<String> combo2 = new JComboBox<>(choices2);
		combo1.setSelectedItem(defaultChoice1);
		combo2.setSelectedItem(defaultChoice2);
		final JComponent[] inputs = new JComponent[] { new JLabel(choice1Label), combo1, new JLabel(choice2Label), combo2 };
		final int result = JOptionPane.showConfirmDialog(parent, inputs, title, JOptionPane.OK_CANCEL_OPTION,
				JOptionPane.QUESTION_MESSAGE);
		if (result == JOptionPane.OK_OPTION) {
			return new String[] { (String) combo1.getSelectedItem(),  (String) combo2.getSelectedItem() };
		}
		return null;
	}

	public String[] getChoiceWithInput(final String message, final String title, final String[] choices,
									   final String defaultChoice, final String defaultInput) {
		final JComboBox<String> combo = new JComboBox<>(choices);
		combo.setSelectedItem(defaultChoice);
		final JTextField input = new JTextField(defaultInput);
		Fields.addClearButton(input);
		final JComponent[] inputs = new JComponent[] { new JLabel(message), combo, input };
		final int result = JOptionPane.showConfirmDialog(parent, inputs, title, JOptionPane.OK_CANCEL_OPTION,
				JOptionPane.QUESTION_MESSAGE);
		if (result == JOptionPane.OK_OPTION) {
			return new String[] { (String) combo.getSelectedItem(), input.getText() };
		}
		return null;
	}

	public Object[] getChoiceAndDouble(final String message, final String title, final String[] choices,
									   final String defaultChoice, final Double defaultValue) {
		final String[] result = getChoiceWithInput(message, title, choices, defaultChoice,
				String.valueOf(defaultValue));
		if (result != null) {
			try {
				final NumberFormat nf = NumberFormat.getInstance(Locale.US);
				final Number number = nf.parse(result[1]);
				return new Object[] { result[0], number.doubleValue() };
			} catch (final ParseException ignored) {
				return new Object[] { result[0], Double.NaN };
			}
		}
		return null;
	}

	public String getChoice(final String message, final String title, final String[] choices,
							final String[] descriptions, final String defaultChoice) {
		return getChoice(message, title, choices, descriptions, defaultChoice, null);
	}

	/**
	 * Same as {@link #getChoice(String, String, String[], String[], String)}, but with each row of the
	 * choice list prefixed by an icon.
	 *
	 * @param iconResolver resolves the icon for row {@code index} of the eventual {@link JList} (the
	 *                     list itself is passed in, e.g. for sizing/coloring via {@link IconFactory#listIcon
	 *                     (JList, IconFactory.GLYPH)}), or {@code null} for no icons (same as the 5-arg
	 *                     overload)
	 */
	public String getChoice(final String message, final String title, final String[] choices,
							final String[] descriptions, final String defaultChoice,
							final BiFunction<JList<?>, Integer, Icon> iconResolver) {
		return getChoice(message, title, choices, descriptions, defaultChoice, iconResolver, List.of());
	}

	/**
	 * A button displayed below the description of the selected choice of
	 * {@link #getChoice(String, String, String[], String[], String, BiFunction, List)}
	 *
	 * @param label     the button label
	 * @param icon      the button icon (can be null)
	 * @param tooltip   the button tooltip (can be null)
	 * @param doneLabel the label shown after the button is pressed (e.g., "Copied"), until the selection
	 *                  changes. Null to keep {@code label}
	 * @param enabled   tests whether the button is enabled for the choice at the given index
	 * @param run       the action, given the index of the selected choice
	 */
	public record ChoiceAction(String label, Icon icon, String tooltip, String doneLabel,
							   IntPredicate enabled, IntConsumer run) {}

	/**
	 * Same as {@link #getChoice(String, String, String[], String[], String, BiFunction)}, with additional buttons
	 * below the description of the selected choice.
	 *
	 * @param actions the buttons to be displayed. Evaluated once: the presence of buttons cannot change while the
	 *                prompt is displayed. Null or empty for none (same as the 6-arg overload)
	 */
	public String getChoice(final String message, final String title, final String[] choices,
							final String[] descriptions, final String defaultChoice,
							final BiFunction<JList<?>, Integer, Icon> iconResolver,
							final List<ChoiceAction> actions) {
		final List<ChoiceAction> acts = (actions == null) ? List.of() : actions;
		final JTextArea ta = new JTextArea();
		ta.setRows(6);
		ta.setWrapStyleWord(true);
		ta.setLineWrap(true);
		ta.setEditable(false);
		ta.setFocusable(true); // allow text to be copied
		int defIdx = Arrays.asList(choices).indexOf(defaultChoice);
		if (defIdx < 0)
			defIdx = 0;

		final DefaultListModel<String> listModel = new DefaultListModel<>();
		listModel.addAll(List.of(choices));
		final JList<String> list = new JList<>(listModel) {
			@Override // see ListSearchable.java
			public int getNextMatch(final String prefix, final int startIndex, final Position.Bias bias) {
				return -1;
			}
		};
		list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
		if (iconResolver != null)
			list.setCellRenderer(iconListCellRenderer(iconResolver));
		list.setVisibleRowCount(Math.min(20, choices.length));
		final List<JButton> actionButtons = new ArrayList<>(acts.size());
		for (final ChoiceAction action : acts) {
			final JButton button = Buttons.smallButton(action.label());
			button.setIcon(action.icon());
			button.setToolTipText(action.tooltip());
			button.addActionListener(e -> {
				final int idx = list.getSelectedIndex();
				if (idx < 0) return;
				action.run().accept(idx);
				if (action.doneLabel() != null) button.setText(action.doneLabel());
			});
			actionButtons.add(button);
		}
		final Runnable syncActions = () -> {
			final int idx = list.getSelectedIndex();
			for (int i = 0; i < acts.size(); i++) {
				actionButtons.get(i).setText(acts.get(i).label());
				actionButtons.get(i).setEnabled(idx >= 0 && acts.get(i).enabled().test(idx));
			}
		};
		list.addListSelectionListener(e -> {
			ta.setText(descriptions[list.getSelectedIndex()]);
			ta.setCaretPosition(0);
			syncActions.run();
		});
		list.setSelectedIndex(defIdx);
		list.ensureIndexIsVisible(defIdx);
		ta.setText(descriptions[defIdx]);
		ta.setCaretPosition(0);
		ta.setBackground(list.getBackground());

		final GridBagLayout layout = new GridBagLayout();
		final GridBagConstraints gbc = defaultGbc();
		final JPanel panel = new JPanel(layout);
		panel.add(getLabel(message),gbc);
		gbc.gridy++;
		panel.add(ScrollPanes.create(list), gbc);
		gbc.gridy++;
		panel.add(new JLabel("<HTML>&nbsp;"), gbc); // spacer
		gbc.gridy++;
		panel.add(ScrollPanes.create(ta), gbc);
		if (!actionButtons.isEmpty()) {
			final JPanel actionPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
			actionButtons.forEach(actionPanel::add);
			gbc.gridy++;
			panel.add(actionPanel, gbc);
		}
		if (choices.length >  4) {
			final Searchable searchable = SNTSearchableBar.newListSearchable(list, object -> {
				final int idx = listModel.indexOf(object);
				return (choices[idx] + " " + descriptions[idx]).replaceAll("\\r?\\n", " ");
			});
			final SNTSearchableBar searchableBar = new SNTSearchableBar(searchable);
			searchableBar.setVisibleButtons(SNTSearchableBar.SHOW_NAVIGATION | SNTSearchableBar.SHOW_STATUS);
			searchableBar.setHighlightAll(false); // only one item can be selected in the choice list
			searchableBar.setStatusLabelPlaceholder(String.format("%d choice(s) available...", listModel.size())); // cannot be empty
			searchableBar.setGuiUtils(this);
			gbc.gridy++;
			panel.add(new JLabel("<HTML>&nbsp;"), gbc); // spacer
			gbc.gridy++;
			panel.add(searchableBar, gbc);
		}

		final int promptResult = JOptionPane.showOptionDialog(parent, panel, title, JOptionPane.OK_CANCEL_OPTION,
				(choices.length < 6) ? JOptionPane.QUESTION_MESSAGE : JOptionPane.PLAIN_MESSAGE, null,
				new String[] { "OK", "Cancel" }, list);
		return (promptResult == JOptionPane.OK_OPTION) ? list.getSelectedValue() : null;
	}

	/**
	 * A {@link ListCellRenderer} that prefixes each row with an icon resolved by {@code iconResolver},
	 * for a {@link JList} whose items don't otherwise carry icon info (e.g. plain {@code String}
	 * choices, as in {@link #getChoice(String, String, String[], String[], String, BiFunction)}).
	 *
	 * @param iconResolver given the list (for sizing/coloring) and a row index, returns that row's icon,
	 *                     or {@code null} for no icon on that row
	 */
	public static ListCellRenderer<Object> iconListCellRenderer(final BiFunction<JList<?>, Integer, Icon> iconResolver) {
		return new DefaultListCellRenderer() {
			final int ICON_TEXT_GAP = 10; // JLabel default (~4px) is too cramped with IconFactory#doubleIcon

			@Override
			public Component getListCellRendererComponent(final JList<?> list, final Object value, final int index,
														  final boolean isSelected, final boolean cellHasFocus) {
				final JLabel label = (JLabel) super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
				label.setIcon(iconResolver.apply(list, index));
				label.setIconTextGap(ICON_TEXT_GAP);
				return label;
			}
		};
	}

	private JList<String> getJList(final String[] choices, final String defaultChoice) {
		final JList<String> list = new JList<>(choices);
		list.setSelectedValue(defaultChoice, true);
		list.addKeyListener(new KeyAdapter() {
			private static final int DELAY = 300; // 300ms delay between searches
			private String typedString;
			private long lastKeyTyped;

			@Override
			public void keyTyped(final KeyEvent e) {
				final char ch = e.getKeyChar();
				if (!Character.isLetterOrDigit(ch)) {
					return;
				}
				if (lastKeyTyped + DELAY < System.currentTimeMillis()) {
					typedString = "";
				}
				lastKeyTyped = System.currentTimeMillis();
				typedString += Character.toLowerCase(ch);
				for (int i = 0; i < list.getModel().getSize(); i++) {
					final String str = list.getModel().getElementAt(i).toLowerCase();
					if (str.startsWith(typedString)) {
						list.setSelectedIndex(i);
						list.ensureIndexIsVisible(i);
						break;
					}
				}
			}
		});
		return list;
	}

	public List<String> getMultipleChoices(final String title, final String[] choices, final String defaultChoice) {
		final JList<String> list = getJList(choices, defaultChoice);
		if (JOptionPane.showConfirmDialog(parent, ScrollPanes.create(list), title,
				JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE) == JOptionPane.OK_OPTION)
			return list.getSelectedValuesList();
		return null;
	}

	public Object[] getMultipleChoicesAndChoice(final String title,
												final String[] choices1, final String defaultChoice1, final boolean multipleSelectionAllowed1,
												final String[] choices2, final String defaultChoice2) {
		final JList<String> list1 = getJList(choices1, defaultChoice1);
		list1.setSelectionMode((multipleSelectionAllowed1) ? ListSelectionModel.MULTIPLE_INTERVAL_SELECTION : ListSelectionModel.SINGLE_SELECTION);
		final JComboBox<String> combo = new JComboBox<>(choices2);
		combo.setSelectedItem(defaultChoice2);
		final JPanel panel = new JPanel();
		panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
		panel.add(ScrollPanes.create(list1));
		panel.add(combo);
		if (JOptionPane.showConfirmDialog(parent, panel, title,
				JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE) == JOptionPane.OK_OPTION) {
			return new Object[] { list1.getSelectedValuesList(), combo.getSelectedItem() };
		}
		return null;
	}

	public boolean[] getPersistentConfirmation(final String msg, final String title) {
		return getConfirmationAndOption(msg, title, "Remember my choice and do not prompt me again", false);
	}

	public boolean[] getConfirmationAndOption(final String msg, final String title, final String checkboxLabel,
											  final boolean checkboxDefault, final String[] yesNoButtonLabels) {
		final JCheckBox checkbox = new JCheckBox();
		checkbox.setText(getWrappedText(checkbox, checkboxLabel));
		checkbox.setSelected(checkboxDefault);
		final Object[] params = { getLabel(msg), checkbox };
		final int dialog = yesNoDialog(params, title, yesNoButtonLabels);
		final boolean result = dialog == JOptionPane.YES_OPTION;
		return new boolean[] { result, checkbox.isSelected() };
	}

	public boolean[] getConfirmationAndOption(final String msg, final String title, final String checkboxLabel,
											  final boolean checkboxDefault) {
		return getConfirmationAndOption(msg, title, checkboxLabel, checkboxDefault, null);

	}

	/**
	 * Displays the "Hold [key] to..." keyboard tip (shared by the InteractiveTracerCanvas and Bdv/Bvv context
	 * menus), unless the user opted out of it. The opt-out is remembered for the session
	 *
	 * @param prefs the preferences holding the opt-out flag
	 * @param key   the key to be held, e.g., "H"
	 * @param msg   what the key does, e.g., "temporarily hide paths"
	 */
	public void showKeyTip(final SNTPrefs prefs, final String key, final String msg) {
		final String pref = "key-skipnag" + key;
		if (prefs.getTemp(pref, false)) return;
		final Boolean skipNag = getPersistentWarning("Tip: Hold \"" + key + "\" to " + msg + ".", "Keyboard Operation");
		if (skipNag != null) prefs.setTemp(pref, skipNag);
	}

	/**
	 * Displays a warning that users can opt out of (for the session) and must acknowledge to proceed.
	 *
	 * @param prefs the preferences holding the opt-out flag
	 * @param key   the preference key identifying the warning
	 * @param msg   the warning (can be HTML)
	 * @param title the dialog title
	 * @return false if the dialog was dismissed (the operation should be aborted), true otherwise (including when
	 *         the user opted out of the warning earlier)
	 */
	public boolean showWarningOnce(final SNTPrefs prefs, final String key, final String msg, final String title) {
		if (prefs.getTemp(key, false)) return true;
		final Boolean skipNag = getPersistentWarning(msg, title);
		if (skipNag == null) return false;
		prefs.setTemp(key, skipNag);
		return true;
	}

	/**
	 * Displays a dialog with radio button choices, optional info text, and an optional checkbox.
	 * Useful for operations that require a selection with additional context and options.
	 *
	 * @param title          the dialog title
	 * @param message        the message/prompt shown at the top (can be HTML)
	 * @param choices        array of choices to display as radio buttons
	 * @param defaultChoice  the initially selected choice (must be in choices array)
	 * @param infoText       optional informational text shown below the choices (null to hide)
	 * @param checkboxLabel  optional checkbox label (null to hide checkbox)
	 * @param checkboxDefault default state of checkbox (ignored if checkboxLabel is null)
	 * @return Object array: {selectedChoice (String), checkboxSelected (Boolean)},
	 *         or null if canceled. checkboxSelected is false if checkbox was hidden.
	 */
	public Object[] getChoiceWithOptionAndInfo(final String title, final String message,
											   final String[] choices, final String defaultChoice,
											   final String infoText, final String checkboxLabel, final boolean checkboxDefault) {

		// Build the panel
		final JPanel panel = new JPanel(new GridBagLayout());
		final GridBagConstraints gbc = new GridBagConstraints();
		gbc.anchor = GridBagConstraints.LINE_START;
		gbc.gridwidth = GridBagConstraints.REMAINDER;
		gbc.fill = GridBagConstraints.HORIZONTAL;
		gbc.insets = new Insets(2, 0, 2, 0);
		gbc.weightx = 1.0;
		gbc.gridx = 0;
		gbc.gridy = 0;

		// Message label
		if (message != null && !message.isEmpty()) {
			panel.add(getLabel(message), gbc);
			gbc.gridy++;
			gbc.insets = new Insets(8, 0, 2, 0); // Add some space after message
		}

		// Radio buttons for choices
		final ButtonGroup buttonGroup = new ButtonGroup();
		final JRadioButton[] radioButtons = new JRadioButton[choices.length];

		int defaultIndex = 0;
		for (int i = 0; i < choices.length; i++) {
			if (choices[i].equals(defaultChoice)) {
				defaultIndex = i;
			}
			radioButtons[i] = new JRadioButton(choices[i]);
			buttonGroup.add(radioButtons[i]);
			gbc.insets = new Insets(2, 10, 2, 0); // Indent radio buttons slightly
			panel.add(radioButtons[i], gbc);
			gbc.gridy++;
		}
		if (defaultIndex < radioButtons.length)
			radioButtons[defaultIndex].setSelected(true);

		// Info text (optional)
		if (infoText != null && !infoText.isEmpty()) {
			gbc.insets = new Insets(10, 0, 2, 0); // Add space before info
			final JLabel infoLabel = getLabel(infoText);
			infoLabel.setEnabled(false); // Dimmed appearance for secondary info
			panel.add(infoLabel, gbc);
			gbc.gridy++;
		}

		// Checkbox (optional)
		final JCheckBox checkbox;
		if (checkboxLabel != null && !checkboxLabel.isEmpty()) {
			checkbox = new JCheckBox();
			checkbox.setText(getWrappedText(checkbox, checkboxLabel));
			checkbox.setSelected(checkboxDefault);
			gbc.insets = new Insets(10, 0, 2, 0); // Add space before checkbox
			panel.add(checkbox, gbc);
			gbc.gridy++;
		} else {
			checkbox = null;
		}

		// Show dialog
		final int result = JOptionPane.showConfirmDialog(parent, panel, title,
				JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE);

		if (result == JOptionPane.OK_OPTION) {
			// Find selected choice
			String selectedChoice = (choices.length == 0) ? null : choices[0];
			for (int i = 0; i < radioButtons.length; i++) {
				if (radioButtons[i].isSelected()) {
					selectedChoice = choices[i];
					break;
				}
			}
			final boolean checkboxSelected = checkbox != null && checkbox.isSelected();
			return new Object[] { selectedChoice, checkboxSelected };
		}
		return null;
	}

	/* returns true if user does not want to be warned again */
	public Boolean getPersistentWarning(final String msg, final String title) {
		return getPersistentDialog(msg, title, JOptionPane.WARNING_MESSAGE);
	}

	private Boolean getPersistentDialog(final String msg, final String title, final int type) {
		final JPanel msgPanel = new JPanel();
		msgPanel.setLayout(new BorderLayout());
		msgPanel.add(getLabel(msg), BorderLayout.CENTER);
		final JCheckBox checkbox = new JCheckBox();
		checkbox.setText(getWrappedText(checkbox, "Do not remind me again"));
		msgPanel.add(checkbox, BorderLayout.SOUTH);
		if (JOptionPane.showConfirmDialog(parent, msgPanel, title, JOptionPane.DEFAULT_OPTION,
				type) != JOptionPane.OK_OPTION)
			return null;
		else
			return checkbox.isSelected();
	}

	public Component getParent() {
		return parent;
	}

	public String getString(final String promptMsg, final String promptTitle,
							final String defaultValue)
	{
		return (String) getObj(promptMsg, promptTitle, defaultValue);
	}

	public String[] getStrings(final String promptTitle, final String[] labels, final String[] defaultValues,
		final String optionalMsg) {
		final JTextField[] fields = new JTextField[labels.length];
		final JPanel panel = new JPanel(new GridBagLayout());
		final GridBagConstraints c = new GridBagConstraints();
		for (int i = 0; i < labels.length; i++) {
			c.gridy = i;
			c.gridx = 0;
			c.fill = 0;
			c.anchor = GridBagConstraints.EAST;
			panel.add(new JLabel(labels[i]), c);
			c.gridx = 1;
			c.fill = 1;
			c.anchor = GridBagConstraints.WEST;
			fields[i] = new JTextField(20);
			Fields.addClearButton(fields[i]);
			fields[i].setText(defaultValues[i]);
			panel.add(fields[i], c);
		}
		if (optionalMsg != null) {
			c.gridx = 0;
			c.gridy++;
			c.gridwidth = 2;
			c.insets.top += 10;
			panel.add(new JLabel(optionalMsg), c);
		}
		final int result = JOptionPane.showConfirmDialog(parent, panel, promptTitle, JOptionPane.OK_CANCEL_OPTION,
				JOptionPane.PLAIN_MESSAGE);
		if (result == JOptionPane.OK_OPTION) {
			final String[] values = new String[labels.length];
			for (int i = 0; i < labels.length; i++)
				values[i] = fields[i].getText();
			return values;
		}
		return null;
	}

	public String[] getStrings(final String promptTitle, final Map<String, List<String>> choicesMap,
							   final String... defaultChoices) {
		final List<JComboBox<String>> fields = new ArrayList<>(choicesMap.size());
		final JPanel panel = new JPanel(new GridBagLayout());
		final GridBagConstraints c = new GridBagConstraints();
		final int[] index = { 0 };
		choicesMap.forEach((k, v) -> {
			c.gridy = index[0];
			c.gridx = 0;
			c.fill = 0;
			c.anchor = GridBagConstraints.EAST;
			panel.add(new JLabel(k), c);
			c.gridx = 1;
			c.fill = 1;
			c.anchor = GridBagConstraints.WEST;
			final JComboBox<String> field = new JComboBox<>(v.toArray(new String[0]));
			fields.add(field);
			if (index[0] < defaultChoices.length)
				field.setSelectedItem(defaultChoices[index[0]]);
			panel.add(field, c);
			index[0]++;
		});
		final int result = JOptionPane.showConfirmDialog(parent, panel, promptTitle, JOptionPane.OK_CANCEL_OPTION,
				JOptionPane.PLAIN_MESSAGE);
		if (result == JOptionPane.OK_OPTION) {
			final String[] values = new String[fields.size()];
			for (int i = 0; i < fields.size(); i++)
				values[i] = (String) fields.get(i).getSelectedItem();
			return values;
		}
		return null;
	}

	public Set<String> getStringSet(final String promptMsg, final String promptTitle,
									final Collection<String> defaultValues) {
		final String userString = getString(promptMsg, promptTitle, toString(defaultValues));
		if (userString == null)
			return null;
		final TreeSet<String> uniqueWords = new TreeSet<>(Arrays.asList(userString.split(",\\s*")));
		uniqueWords.remove("");
		return uniqueWords;
	}

	/**
	 * Simplified color chooser for ColorRGB.
	 *
	 * @see #getColor(String, Color, String...)
	 */
	public ColorRGB getColorRGB(final String title, final ColorRGB defaultValue,
								final String... panes)
	{
		final Color def = (defaultValue == null) ? null : new Color(defaultValue.getRed(), defaultValue.getGreen(),
				defaultValue.getBlue());
		final Color color = getColor(title, def, panes);
		if (color == null) return null;
		return new ColorRGB(color.getRed(), color.getGreen(), color.getBlue());
	}

	/**
	 * Simplified color chooser.
	 *
	 * @param title the title of the chooser dialog
	 * @param defaultValue the initial color set in the chooser
	 * @param panes the panes a list of strings specifying which tabs should be
	 *          displayed. In most platforms this includes: "Swatches", "HSB" and
	 *          "RGB". Note that e.g., the GTK L&amp;F may only include the
	 *          default GtkColorChooser pane. Set to null to include all available
	 *          panes.
	 * @return the color
	 */
	public Color getColor(final String title, final Color defaultValue, final String... panes) {
		assert SwingUtilities.isEventDispatchThread();
		Colors.colorChooser(defaultValue);

		// remove spurious panes
		List<String> allowedPanels;
		if (panes != null) {
			allowedPanels = Arrays.asList(panes);
			for (final AbstractColorChooserPanel accp : colorChooser.getChooserPanels()) {
				if (!allowedPanels.contains(accp.getDisplayName()) && colorChooser
						.getChooserPanels().length > 1) colorChooser.removeChooserPanel(accp);
			}
		}

		class ColorTracker implements ActionListener {

			private final JColorChooser chooser;
			private Color color;

			public ColorTracker(final JColorChooser c) {
				chooser = c;
			}

			@Override
			public void actionPerformed(final ActionEvent e) {
				color = chooser.getColor();
			}

			public Color getColor() {
				return color;
			}
		}

		final ColorTracker ok = new ColorTracker(colorChooser);
		final JDialog dialog = JColorChooser.createDialog(parent, title, true, colorChooser, ok, null);
		makeVisible(dialog, true);
		return ok.getColor();
	}

	public Double getDouble(final String promptMsg, final String promptTitle,
							final Number defaultValue)
	{
		try {
			final NumberFormat nf = NumberFormat.getInstance(Locale.US);
			final Number number = nf.parse((String) getObj(promptMsg, promptTitle,
					defaultValue));
			return number.doubleValue();
		}
		catch (final NullPointerException ignored) {
			return null; // user pressed cancel
		}
		catch (final ParseException ignored) {
			return Double.NaN; // invalid user input
		}
	}

	public Integer getPercentage(final String promptMsg, final String promptTitle,
								 final int defaultValue) {
		return getInt(promptMsg, promptTitle, defaultValue, 0, 100);
	}

	public Double getDouble(final String promptMsg, final String promptTitle,
							final double defaultValue, final double min, final double max, final String unit) {
		// Scale factor: enough decimal places for the range.
		final int scale = 10;
		final int iMin = (int) Math.round(min * scale);
		final int iMax = (int) Math.round(max * scale);
		final int iDefault = (int) Math.round(Math.min(Math.max(defaultValue, min), max) * scale);

		final JSlider slider = new JSlider(iMin, iMax, iDefault);
		slider.setPaintLabels(true);
		slider.setPaintTicks(true);

		// Ticks: I. Calculate the raw step size based on a target density (e.g., 5 segments)
		final int range = iMax - iMin;
		final double rawStep = range / 5.0;

		// Ticks: II. Find the power of 10 (magnitude) of that step
		final double magnitude = Math.pow(10, Math.floor(Math.log10(rawStep)));
		final double residual = rawStep / magnitude;

		// Ticks: III. Round the residual to a "clean" human-friendly number
		double cleanStep;
		if (residual < 1.5) cleanStep = 1.0;
		else if (residual < 3.0) cleanStep = 2.0;
		else if (residual < 7.0) cleanStep = 5.0;
		else cleanStep = 10.0;
		final int majorSpacing = (int) (cleanStep * magnitude);
		final int minorSpacing = majorSpacing / 2;
		slider.setMajorTickSpacing(Math.max(1, majorSpacing));
		slider.setMinorTickSpacing(Math.max(1, minorSpacing));

		final String unt = (unit == null) ? "" : unit;
		final java.util.Hashtable<Integer, JLabel> labels = new java.util.Hashtable<>();
		labels.put(iMin, new JLabel(String.format("%.1f%s", min, unt)));
		labels.put(iMax, new JLabel(String.format("%.1f%s", max, unt)));
		slider.setLabelTable(labels);
		slider.setMajorTickSpacing(majorSpacing);
		slider.setMinorTickSpacing(majorSpacing / 2 > 0 ? majorSpacing / 2 : 1);

		// Live readout so the user sees the exact current value
		final JLabel readout = new JLabel(String.format("%.1f%s", defaultValue, unt), JLabel.CENTER);
		slider.addChangeListener(e ->
				readout.setText(String.format("%.1f%s", (slider.getValue() / (double) scale), unt)));
		final JComponent[] inputs = {getLabel(promptMsg), slider, readout};
		final int result = JOptionPane.showConfirmDialog(parent, inputs, promptTitle,
				JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
		if (result == JOptionPane.OK_OPTION)
			return slider.getValue() / (double) scale;
		return null;
	}

	public Integer getInt(final String promptMsg, final String promptTitle,
						  final int defaultValue, final int min, final int max) {
		final JSlider slider = new JSlider(min, max, defaultValue);
		slider.setPaintLabels(true);
		slider.setPaintTicks(true);
		slider.setMajorTickSpacing( (max - min) / 5);
		slider.setMinorTickSpacing( (max - min) / 5 / 2);
		final JComponent[] inputs = new JComponent[] { getLabel(promptMsg), slider };
		final int result = JOptionPane.showConfirmDialog(parent, inputs, promptTitle, JOptionPane.OK_CANCEL_OPTION,
				JOptionPane.PLAIN_MESSAGE);
		if (result == JOptionPane.OK_OPTION) {
			return slider.getValue();
		}
		return null;
	}

	public Number[] getTwoNumbers(final String promptMsg, final String promptTitle,
								  final Number[] defaultValues, final String[] labels, final int decimalPlaces) {
		if (labels.length != 2 && defaultValues.length != 2) {
			throw new IllegalArgumentException("length of defaultValues/labels is not 2");
		}
		final SNTPoint result = getCoordinatesInternal(promptMsg, promptTitle,
				SNTPoint.of(defaultValues[0], defaultValues[1], -1), labels, decimalPlaces, null);
		return (result == null) ? null : new Number[]{result.getX(), result.getY()};
	}

	public Number[] getThreeNumbers(final String promptMsg, final String promptTitle,
									final Number[] defaultValues, final String[] labels, final int decimalPlaces) {
		if (labels.length != 3 && defaultValues.length != 3) {
			throw new IllegalArgumentException("length of defaultValues/labels is not 3");
		}
		final SNTPoint result = getCoordinatesInternal(promptMsg, promptTitle,
				SNTPoint.of(defaultValues), labels, decimalPlaces, null);
		return (result == null) ? null : new Number[]{result.getX(), result.getY(), result.getZ()};
	}

	public SNTPoint getCoordinates(final String promptMsg, final String promptTitle,
								   final SNTPoint defaultValue, final int decimalPlaces, final SNTPoint resetValue) {
		return getCoordinatesInternal(promptMsg, promptTitle,
				defaultValue, new String[]{"X", "Y", "Z"}, decimalPlaces, resetValue);
	}

	public SNTPoint getCoordinatesInternal(final String promptMsg, final String promptTitle, final SNTPoint defaultValue,
										   String[] labels, final int decimalPlaces, final SNTPoint resetValue) {
		if (labels.length < 2 || labels.length > 3) {
			throw new IllegalArgumentException("Only 2 or 3 values can be retrieved");
		}
		final JPanel panel = new JPanel(new FlowLayout());
		final SNTPoint def = (defaultValue == null) ? SNTPoint.of(0, 0, 0) : defaultValue;
		panel.add(new JLabel(promptMsg));
		final boolean twoD = labels.length == 2;
		final double[] values = (twoD) ? new double[]{def.getX(), def.getY()} : new double[]{def.getX(), def.getY(), def.getZ()};
		final JSpinner[] spinners = new JSpinner[(twoD) ? 2 : 3];
		for (int i = 0; i < spinners.length; i++) {
			panel.add(new JLabel(labels[i]));
			spinners[i] = (decimalPlaces == 0) ?
					Fields.integerSpinner((int) values[i], -10000, 10000, 10, true) :
					Fields.doubleSpinner(values[i], -10000, 10000, 10, decimalPlaces);
			panel.add(spinners[i]);
		}

		// Define your custom button arrays
		Object[] options3 = { "OK", "Reset", "Cancel" };
		Object[] options2 = { "OK", "Cancel" };

		// Select the correct options array and default button based on your condition
		final Object[] selectedOptions = (resetValue != null) ? options3 : options2;
		final Object defaultOption = selectedOptions[0]; // Focuses the first button by default

		final int result = JOptionPane.showOptionDialog(
				parent,
				panel,
				promptTitle,
				(resetValue != null) ? JOptionPane.YES_NO_CANCEL_OPTION : JOptionPane.OK_CANCEL_OPTION,
				JOptionPane.PLAIN_MESSAGE,
				null, // No custom icon
				selectedOptions, // button labels
				defaultOption // initial button focus
		);

		if ((resetValue != null && result == JOptionPane.YES_OPTION) || result == JOptionPane.OK_OPTION ) {
			return (twoD) ?
					SNTPoint.of((Number) spinners[0].getValue(), (Number) spinners[1].getValue(), -1)
					: SNTPoint.of((Number) spinners[0].getValue(), (Number) spinners[1].getValue(), (Number) spinners[2].getValue());
		}
		if (resetValue != null && result == JOptionPane.NO_OPTION) {
			return resetValue;
		}
		return null;
	}

	public float[] getRange(final String promptMsg, final String promptTitle, final float[] defaultRange) {
		final String s = getString(promptMsg, promptTitle, SNTUtils.formatDouble(defaultRange[0], 3) + "-"
				+ SNTUtils.formatDouble(defaultRange[1], 3));
		if (s == null)
			return null; // user pressed cancel
		final float[] values = { Float.NaN, Float.NaN };
		try {
			// Regex that handles scientific notation (e.g., 1.5e-10, 2E+5, -3.14e2)
			// Pattern breakdown:
			//   [-+]?           - optional sign
			//   \\d*\\.?\\d+    - digits with optional decimal point (at least one digit required)
			//   (?:[eE][-+]?\\d+)?  - optional exponent part (e or E followed by optional sign and digits)
			final String numberPattern = "[-+]?\\d*\\.?\\d+(?:[eE][-+]?\\d+)?";
			final String regex = "(" + numberPattern + ")\\s*-\\s*(" + numberPattern + ")";
			final Pattern pattern = Pattern.compile(regex);
			final Matcher matcher = pattern.matcher(s.trim());
			if (matcher.find()) {
				values[0] = Float.parseFloat(matcher.group(1));
				values[1] = Float.parseFloat(matcher.group(2));
			}
		} catch (final NumberFormatException ignored) {
			// Return NaN values which will be handled by caller
		}
		return values;
	}

	public void adjustComponentThroughPrompt(final Component container) {

		class DimensionFields implements DocumentListener {

			final JTextField wField;
			final JTextField hField;
			final JCheckBox lockBox;
			final int[] newDims;
			int origWidth, origHeight;
			boolean lockRatio = true;
			boolean pauseSyncFields;

			DimensionFields() {
				newDims = new int[2];
				wField = intField();
				hField = intField();
				lockBox = new JCheckBox("Constrain aspect ratio", lockRatio);
				lockBox.addItemListener(e -> lockRatio = lockBox.isSelected());
			}

			JTextField intField() {
				final NumberFormat format = NumberFormat.getIntegerInstance();
				format.setGroupingUsed(false);
				final NumberFormatter formatter = new NumberFormatter(format);
				formatter.setMinimum(0);
				formatter.setMaximum(Integer.MAX_VALUE);
				formatter.setAllowsInvalid(false);
				final JFormattedTextField field = new JFormattedTextField(formatter);
				field.setColumns(5);
				field.getDocument().addDocumentListener(this);
				return field;
			}

			JPanel panel() {
				final JPanel panel = new JPanel();
				panel.add(new JLabel("Width:"));
				panel.add(wField);
				panel.add(new JLabel("Height:"));
				panel.add(hField);
				panel.add(lockBox);
				return panel;
			}

			int parseInt(final JTextField field) {
				try {
					return Integer.parseInt(field.getText());
				} catch (final NumberFormatException e) {
					return 500;// NumberFormatter ensures this never happens
				}
			}

			void forceAspectRatio(final DocumentEvent e) {
				pauseSyncFields = true;
				if (e.getDocument() == hField.getDocument()) { // height is being set: Adjust width
					newDims[1] = parseInt(hField);
					newDims[0] = Math.round(((float) (newDims[1] * origWidth) / origHeight));
					wField.setText("" + newDims[0]);
				} else { // width is being set: Adjust height
					newDims[0] = parseInt(wField);
					newDims[1] = Math.round(((float) (newDims[0] * origHeight) / origWidth));
					hField.setText("" + newDims[1]);
				}
				pauseSyncFields = false;

			}

			void prompt() {
				origWidth = container.getWidth();
				origHeight = container.getHeight();
				wField.setText("" + origWidth);
				hField.setText("" + origHeight);
				final int result = JOptionPane.showConfirmDialog(parent, panel(), "New Dimensions",
						JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
				if (result == JOptionPane.OK_OPTION) {
					final double w = Fields.extractDouble(wField);
					final double h = Fields.extractDouble(hField);
					if (Double.isNaN(w) || w <= 0 || Double.isNaN(h) || h <= 0) {
						GuiUtils.errorPrompt("Width and Height must > 0.");
						return;
					}
					container.setSize((int) w, (int) h);
				}
			}

			@Override
			public void insertUpdate(final DocumentEvent e) {
				if (!pauseSyncFields && lockRatio)
					forceAspectRatio(e);

			}

			@Override
			public void removeUpdate(final DocumentEvent e) {
				if (!pauseSyncFields && lockRatio)
					forceAspectRatio(e);
			}

			@Override
			public void changedUpdate(final DocumentEvent e) {
				if (!pauseSyncFields && lockRatio)
					forceAspectRatio(e);
			}
		}

		new DimensionFields().prompt();
	}

	public File getOpenFile(final String title, final File file, final String... allowedExtensions) {
		final FileNameExtensionFilter filter = (allowedExtensions == null || allowedExtensions.length == 0) ? null
				: new FileNameExtensionFilter(
						"Reconstruction files (" + String.join(",", allowedExtensions) + ")", allowedExtensions);
		return (File) showOpenDialog(title, JFileChooser.FILES_ONLY, false, file, false, filter);
	}

	/**
	 * As {@link #getOpenFile(String, File, String...)}, but the dialog also allows selecting a
	 * directory directly. Needed for pointing directly at an N5/OME-Zarr container; a metadata file
	 * *inside* such a container (e.g. {@code zarr.json}, {@code .zattrs}) can still be selected too.
	 * Both resolve to the same container root,
	 * <p>
	 * NB: unlike most {@code getXxxFile(s)} methods above, this always uses the classic chooser and
	 * ignores {@link SNTPrefs#getUseNativeFileChooser()} -- FlatLaf's {@link SystemFileChooser} (the
	 * native alternative) does not support a mixed files-and-directories selection mode at all.
	 */
	public File getOpenFileOrDirectory(final String title, final File file) {
		final JFileChooser chooser = fileChooser(title, file, JFileChooser.OPEN_DIALOG,
				JFileChooser.FILES_AND_DIRECTORIES);
		return (File) getOpenFileChooserResult(chooser);
	}

	/**
	 * Shows a "Save" dialog, honoring {@link SNTPrefs#getUseNativeFileChooser()}: either SNT's
	 * classic {@link FileChooser} or FlatLaf's {@link SystemFileChooser} (native OS dialog).
	 *
	 * @param title             the dialog title
	 * @param file              a proposed file (name and/or directory) to pre-select, or {@code null}
	 * @param allowedExtensions the choosable extension(s) offered in the dialog's filter; if a
	 *                          single extension is given, it is appended to the chosen file if the
	 *                          user typed a name without it
	 * @return the chosen {@code File}, or {@code null} if the dialog was canceled
	 */
	public File getSaveFile(final String title, final File file, final String... allowedExtensions) {
		final FileNameExtensionFilter filter = (allowedExtensions == null || allowedExtensions.length == 0) ? null
				: new FileNameExtensionFilter(
						"Files of type " + String.join(",", allowedExtensions).toUpperCase(), allowedExtensions);
		File chosenFile = (SNTPrefs.getUseNativeFileChooser()) ? showNativeSaveDialog(title, file, filter)
				: showClassicSaveDialog(title, file, filter);
		if (chosenFile != null && allowedExtensions != null && allowedExtensions.length == 1) {
			final String path = chosenFile.getAbsolutePath();
			final String extension = allowedExtensions[0];
			if (!path.endsWith(extension))
				chosenFile = new File(path + extension);
		}
		SNTPrefs.setLastKnownDir(chosenFile); // null allowed
		return chosenFile;
	}

	private File showClassicSaveDialog(final String title, final File file, final FileNameExtensionFilter filter) {
		File chosenFile = null;
		final JFileChooser chooser = fileChooser(title, file, JFileChooser.SAVE_DIALOG, JFileChooser.FILES_ONLY);
		if (filter != null) chooser.addChoosableFileFilter(filter);
		chooser.setFileFilter(chooser.getAcceptAllFileFilter());
		// HACK: On macOS this seems to help to ensure prompt is displayed as frontmost
		final boolean focused = parent instanceof Window && parent.hasFocus();
		if (focused)
			((Window) parent).toBack();
		if (chooser.showSaveDialog(parent) == JFileChooser.APPROVE_OPTION) {
			chosenFile = chooser.getSelectedFile();
		}
		if (focused)
			((Window) parent).toFront();
		return chosenFile;
	}

	public File[] getReconstructionFiles(final File selectedFile) {
		return (File[]) showOpenDialog("Choose Reconstruction File(s)", JFileChooser.FILES_ONLY, true,
				selectedFile, false, reconstructionFilter());
	}

	// NB: xml (Neurolucida) cannot be told apart by name alone. It is listed here, and validated
	// by the importers once selected
	private static FileNameExtensionFilter reconstructionFilter() {
		final String[] extensions = sc.fiji.snt.util.IOUtils.getReconstructionExtensions(true);
		final String label = java.util.Arrays.stream(extensions).map(e -> "." + e)
				.collect(java.util.stream.Collectors.joining(", "));
		return new FileNameExtensionFilter("Reconstruction files (" + label + ")", extensions);
	}

	public File getFile(final File file, final String extensionWithoutPeriod) {
		final boolean dir = "/".equals(extensionWithoutPeriod);
		final String title = dir ? "Choose Directory" : "Choose " + extensionWithoutPeriod.toUpperCase() + " File";
		final int selectionMode = dir ? JFileChooser.DIRECTORIES_ONLY : JFileChooser.FILES_ONLY;
		// NB: a "/"-named extension filter is meaningless in DIRECTORIES_ONLY mode (both classic
		// and native choosers only ever list directories there), so it is only added for files
		final FileNameExtensionFilter filter = dir ? null
				: new FileNameExtensionFilter(extensionWithoutPeriod.toUpperCase(), extensionWithoutPeriod);
		return (File) showOpenDialog(title, selectionMode, false, file, dir, filter);
	}

	public File getImageFile(final File file) {
		final FileNameExtensionFilter filter = new FileNameExtensionFilter(
				"IJ 'native' formats (.tif, .png, .raw, .zip, etc.)", "tif", "tiff", "dcm",
				"avi", "fits", "pgm", "jpg", "gif", "bmp", "zip", "png", "raw");
		return (File) showOpenDialog("Choose Image File", JFileChooser.FILES_ONLY, false, file, false, filter);
	}

	public File getReconstructionFile(final File file, final String extension) {
		final FileNameExtensionFilter filter = switch (extension) {
			case "swc" -> new FileNameExtensionFilter("SWC files (.swc)", "swc");
			case "traces" -> new FileNameExtensionFilter("SNT TRACES files (.traces)", "traces");
			case "json" -> new FileNameExtensionFilter("JSON files (.json)", "json");
			case "ndf" -> new FileNameExtensionFilter("NeuronJ NDF files (.ndf)", "ndf");
			case "xml" -> new FileNameExtensionFilter("Neurolucida XML files (.xml)", "xml");
			case "labels" -> new FileNameExtensionFilter("AmiraMesh labels (.labels)", "labels");
			case null, default -> reconstructionFilter();
		};
		final String title;
		if (extension == null) title = "Choose Reconstruction File";
		else if ("labels".equals(extension)) title = "Choose LABELS File";
		else title = "Choose Reconstruction (" + extension.toUpperCase() + ") File";
		return (File) showOpenDialog(title, JFileChooser.FILES_ONLY, false, file, false, filter);
	}

	/**
	 * Shows an "Open" dialog, honoring {@link SNTPrefs#getUseNativeFileChooser()}: either SNT's
	 * classic {@link FileChooser} (with its accessory toolbar and drag-and-drop support) or
	 * FlatLaf's {@link SystemFileChooser} (native OS dialog). Only intended for the simple,
	 * extension-filter-based dialogs built by the {@code getXxxFile(s)} methods above - dialogs that
	 * need custom {@code FileFilter}s or {@code FILES_AND_DIRECTORIES} selection (e.g. {@link
	 * #getOpenFileOrDirectory}, {@link #fileChooser}, {@link #getDnDFileChooser()} and their other
	 * callers) should use the classic chooser and may not be affected by this method or the preference.
	 *
	 * @param title          the dialog title
	 * @param selectionMode  {@code JFileChooser.FILES_ONLY} or {@code JFileChooser.DIRECTORIES_ONLY}
	 * @param multiSelection whether multiple files may be selected
	 * @param preset         a file/directory to pre-select or pre-navigate to, or {@code null}
	 * @param presetIsDirectory whether {@code preset} should be treated as a directory to navigate
	 *                          to ({@code setCurrentDirectory}) rather than a file to pre-select
	 *                          ({@code setSelectedFile})
	 * @param filter         the (single) choosable extension filter to add, or {@code null} for none
	 * @return a {@code File} (single-selection) or {@code File[]} (multi-selection), or {@code null}
	 *         if the dialog was canceled
	 */
	private Object showOpenDialog(final String title, final int selectionMode, final boolean multiSelection,
			final File preset, final boolean presetIsDirectory, final FileNameExtensionFilter filter) {
		if (SNTPrefs.getUseNativeFileChooser()) {
			return showNativeOpenDialog(title, selectionMode, multiSelection, preset, presetIsDirectory, filter);
		}
		final JFileChooser fileChooser = GuiUtils.getDnDFileChooser();
		fileChooser.setDialogTitle(title);
		fileChooser.setFileSelectionMode(selectionMode);
		fileChooser.setDialogType(JFileChooser.OPEN_DIALOG);
		fileChooser.setMultiSelectionEnabled(multiSelection);
		if (filter != null) fileChooser.addChoosableFileFilter(filter);
		if (preset != null) {
			if (presetIsDirectory) fileChooser.setCurrentDirectory(preset);
			else fileChooser.setSelectedFile(preset);
		}
		return getOpenFileChooserResult(fileChooser);
	}

	/**
	 * Runs {@code c} on the Event Dispatch Thread (EDT) and returns its result.
	 * Runs immediately if already on the EDT, otherwise blocks until done.
	 *
	 * @param <T> the result type
	 * @param c   the task to run
	 * @return the result of {@code c}
	 * @throws IllegalStateException if the calling thread was interrupted while
	 *                               waiting (its interrupt status is restored)
	 * @throws RuntimeException      the exception thrown by {@code c}, if any
	 *                               (checked exceptions are wrapped)
	 */
	public static <T> T callOnEDT(final Callable<T> c) {
		final FutureTask<T> ft = new FutureTask<>(c);
		try {
			if (SwingUtilities.isEventDispatchThread()) ft.run();
			else SwingUtilities.invokeAndWait(ft);
			return ft.get();
		} catch (final InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Interrupted while waiting for the EDT", e);
		} catch (final ExecutionException | java.lang.reflect.InvocationTargetException e) {
			final Throwable cause = (e.getCause() == null) ? e : e.getCause();
			if (cause instanceof RuntimeException) throw (RuntimeException) cause;
			if (cause instanceof Error) throw (Error) cause;
			throw new RuntimeException(cause);
		}
	}

	/**
	 * As {@link #callOnEDT(Callable)}, for tasks that do not return a value
	 *
	 * @param r the task to run
	 */
	public static void runOnEDT(final Runnable r) {
		callOnEDT(() -> {
			r.run();
			return null;
		});
	}

	private Object showNativeOpenDialog(final String title, final int selectionMode, final boolean multiSelection,
			final File preset, final boolean presetIsDirectory, final FileNameExtensionFilter filter) {
		// Unlike JFileChooser.showOpenDialog(), SystemFileChooser.showOpenDialog() throws
		// IllegalStateException if not called on the EDT
		try {
			return callOnEDT(() -> showNativeOpenDialogOnEDT(title, selectionMode, multiSelection, preset,
					presetIsDirectory, filter));
		} catch (final RuntimeException e) {
			SNTUtils.error("Native file dialog failed", e);
			return null;
		}
	}

	private Object showNativeOpenDialogOnEDT(final String title, final int selectionMode,
			final boolean multiSelection, final File preset, final boolean presetIsDirectory,
			final FileNameExtensionFilter filter) {
		final SystemFileChooser fileChooser = new SystemFileChooser();
		fileChooser.setDialogTitle(title);
		fileChooser.setFileSelectionMode(selectionMode == JFileChooser.DIRECTORIES_ONLY
				? SystemFileChooser.DIRECTORIES_ONLY : SystemFileChooser.FILES_ONLY);
		fileChooser.setMultiSelectionEnabled(multiSelection);
		if (filter != null) {
			fileChooser.addChoosableFileFilter(
					new SystemFileChooser.FileNameExtensionFilter(filter.getDescription(), filter.getExtensions()));
		}
		if (preset != null) {
			if (presetIsDirectory) fileChooser.setCurrentDirectory(preset);
			else fileChooser.setSelectedFile(preset);
		}
		// HACK: On macOS this seems to help to ensure prompt is displayed as frontmost
		final boolean focused = parent instanceof Window && parent.hasFocus();
		if (focused) ((Window) parent).toBack();
		if (fileChooser.showOpenDialog(parent) == SystemFileChooser.APPROVE_OPTION) {
			// NB: unlike JFileChooser, getSelectedFiles() returns the selection in single-selection
			// mode too - see FlatLaf's SystemFileChooser docs
			final File[] result = fileChooser.getSelectedFiles();
			if (result.length > 0) SNTPrefs.setLastKnownDir(result[0]);
			return multiSelection ? result : (result.length > 0 ? result[0] : null);
		}
		if (focused) ((Window) parent).toFront();
		return null;
	}

	/**
	 * As {@link #showNativeOpenDialog}, but for a "Save" dialog. Mirrors {@link
	 * #showClassicSaveDialog}'s behavior (single file, no {@code FILES_AND_DIRECTORIES} support).
	 */
	private File showNativeSaveDialog(final String title, final File preset, final FileNameExtensionFilter filter) {
		// Unlike JFileChooser.showSaveDialog(), SystemFileChooser.showSaveDialog() throws
		// IllegalStateException if not called on the EDT
		try {
			return callOnEDT(() -> showNativeSaveDialogOnEDT(title, preset, filter));
		} catch (final RuntimeException e) {
			SNTUtils.error("Native file dialog failed", e);
			return null;
		}
	}

	private File showNativeSaveDialogOnEDT(final String title, final File preset,
			final FileNameExtensionFilter filter) {
		final SystemFileChooser fileChooser = new SystemFileChooser();
		fileChooser.setDialogTitle(title);
		fileChooser.setFileSelectionMode(SystemFileChooser.FILES_ONLY);
		if (filter != null) {
			fileChooser.addChoosableFileFilter(
					new SystemFileChooser.FileNameExtensionFilter(filter.getDescription(), filter.getExtensions()));
		}
		if (preset != null) {
			if (preset.getParentFile() != null) fileChooser.setCurrentDirectory(preset.getParentFile());
			fileChooser.setSelectedFile(preset);
		}
		// HACK: On macOS this seems to help to ensure prompt is displayed as frontmost
		final boolean focused = parent instanceof Window && parent.hasFocus();
		if (focused) ((Window) parent).toBack();
		File result = null;
		if (fileChooser.showSaveDialog(parent) == SystemFileChooser.APPROVE_OPTION) {
			// NB: unlike JFileChooser, getSelectedFiles() returns the selection in single-selection
			// mode too - see FlatLaf's SystemFileChooser docs (see showNativeOpenDialogOnEDT)
			final File[] selected = fileChooser.getSelectedFiles();
			result = (selected.length > 0) ? selected[0] : null;
		}
		if (focused) ((Window) parent).toFront();
		return result;
	}

	private Object getOpenFileChooserResult(final JFileChooser fileChooser) {
		// HACK: On macOS this seems to help to ensure prompt is displayed as frontmost
		final boolean focused = parent instanceof Window && parent.hasFocus();
		if (focused) ((Window) parent).toBack();
		if (fileChooser.showOpenDialog(parent) == JFileChooser.APPROVE_OPTION) {
			if (fileChooser.isMultiSelectionEnabled()) {
				final File[] result = fileChooser.getSelectedFiles();
				SNTPrefs.setLastKnownDir(result[0]);
				return result;
			} else {
				final File result = fileChooser.getSelectedFile();
				SNTPrefs.setLastKnownDir(result);
				return result;
			}
		}
		if (focused) ((Window) parent).toFront();
		return null;
	}

	public static JFileChooser fileChooser(final String title, final File file, final int type, final int selectionMode) {
		final JFileChooser chooser = getDnDFileChooser();
		chooser.setDialogTitle(title);
		chooser.setFileSelectionMode(selectionMode);
		chooser.setDialogType(type);
		if (file != null) {
			if (selectionMode == JFileChooser.FILES_ONLY) {
				if (file.isDirectory()) {
					chooser.setCurrentDirectory(file);
				} else {
					chooser.setCurrentDirectory(file.getParentFile());
				}
			}
			chooser.setSelectedFile(file);
		}
		return chooser;
	}

	private Object getObj(final String promptMsg, final String promptTitle,
						  final Object defaultValue)
	{
		final String wrappedText = (parent == null) ? promptMsg : getWrappedText(new JLabel(), promptMsg);
		return JOptionPane.showInputDialog(parent, wrappedText, promptTitle,
				JOptionPane.PLAIN_MESSAGE, null, null, defaultValue);
	}

	private JDialog htmlOptionPane(final String msg, final String title, final boolean modal) {
		final JOptionPane op = new JOptionPane(ScrollPanes.create(htmlEditorPane(msg)),
				JOptionPane.PLAIN_MESSAGE, JOptionPane.DEFAULT_OPTION);
		final JDialog d = op.createDialog(parent, title);
		d.setModal(modal);
		d.setResizable(true);
		if (modal) {
			makeVisible(d, true);
		} else {
			SwingUtilities.invokeLater(() -> makeVisible(d, true));
		}
		return d;
	}

	private JEditorPane htmlEditorPane(final String msg) {
		final JEditorPane ep = new JEditorPane("text/html", "");
		ep.setEditable(false);
		final HTMLEditorKit kit = new HTMLEditorKit();
		ep.setEditorKit(kit);
		kit.getStyleSheet().addRule(
				"body{font-family:Verdana,sans-serif; font-size:11.5pt; margin:5px 10px 5px 10px;}");
		ep.setText(msg);
		ep.setCaretPosition(0);
		ep.addHyperlinkListener(e -> {
			if (HyperlinkEvent.EventType.ACTIVATED.equals(e.getEventType()))
				if (e.getURL() != null && "file".equalsIgnoreCase(e.getURL().getProtocol())) {
					try {
						FileChooser.reveal(Path.of(e.getURL().toURI()).toFile());
					} catch (final IOException | IllegalArgumentException | URISyntaxException ex) {
						error("Could not open " + ex.getMessage() + ".");
					}
				} else if (e.getURL() != null)
					openURL(e.getURL().toString());
		});
		return ep;
	}

	public void infoMsg(final String msg, final String title) {
		centeredDialog(msg, title, JOptionPane.INFORMATION_MESSAGE);
	}

	public void centeredMsg(final String msg, final String title) {
		centeredDialog(msg, title, JOptionPane.PLAIN_MESSAGE);
	}

	public void centeredMsg(final String msg, final String title, final String buttonLabel) {
		if (buttonLabel == null) {
			centeredMsg(msg, title);
		} else {
			final String defaultButtonLabel = UIManager.getString("OptionPane.okButtonText");
			UIManager.put("OptionPane.okButtonText", buttonLabel);
			centeredMsg(msg, title);
			UIManager.put("OptionPane.okButtonText", defaultButtonLabel);
		}
	}

	public JDialog dialog(final String msg, final JComponent component,
						  final String title)
	{
		final Object[] params = { getLabel(msg), component };
		final JOptionPane optionPane = new JOptionPane(params,
				JOptionPane.PLAIN_MESSAGE, JOptionPane.DEFAULT_OPTION);
		final JDialog dialog = optionPane.createDialog(parent, title);
		if (parent != null) dialog.setLocationRelativeTo(parent);
		return dialog;
	}

	private int centeredDialog(final String msg, final String title, final int type) {
		final JOptionPane optionPane = new JOptionPane(getLabel(msg), type, JOptionPane.DEFAULT_OPTION);
		final JDialog d = optionPane.createDialog(parent, title);
		if (parent != null) {
			Windows.center(d, parent); // we could also use d.setLocationRelativeTo(parent);
		}
		makeVisible(d, true);
		final Object result = optionPane.getValue();
		return (result instanceof Integer) ? (Integer) result : SwingDialog.UNKNOWN_OPTION;
	}


	public static void displayBanner(final String msg, final Color background, final Component parent) {
		displayBanner(msg, background, parent, SwingConstants.CENTER, true);
	}

	/**
	 * Displays a transient banner over {@code parent}.
	 *
	 * @param msg            the banner text (HTML is supported)
	 * @param background     the background color
	 * @param parent         the component the banner is displayed over
	 * @param position       a {@link SwingConstants} location flag (e.g.,
	 *                       {@code NORTH_EAST}) relative to {@code parent}
	 * @param dismissOnMove  if true, the banner is short-lived (4s), otherwise
	 *                       it stays up longer (10s). In both cases, a click
	 *                       dismisses it
	 */
	public static void displayBanner(final String msg, final Color background, final Component parent,
			final int position, final boolean dismissOnMove) {
		displayBanner(msg, background, parent, position, dismissOnMove, (dismissOnMove) ? 4000 : 10000);
	}

	/**
	 * Same as {@link #displayBanner(String, Color, Component, int, boolean)} but with an explicit
	 * display time, e.g., to give long messages enough time to be read.
	 *
	 * @param timeoutMs the time (in milliseconds) after which the banner fades away. A click dismisses it earlier
	 */
	public static void displayBanner(final String msg, final Color background, final Component parent,
			final int position, final boolean dismissOnMove, final int timeoutMs) {
		if (msg == null || parent == null || !parent.isShowing()) return;
		final Window owner = SwingUtilities.getWindowAncestor(parent);
		final boolean translucent = GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice()
				.isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT);
		final Color bg = (background == null) ? Color.BLACK : background;
		SwingUtilities.invokeLater(() -> {
			if (!parent.isShowing()) return;
			new Banner(owner, msg, bg, SNTColor.contrastColor(bg), translucent).display(parent, position,
					dismissOnMove, timeoutMs);
		});
	}

	/** Rounded, outlined, fading toast used by displayBanner() */
	private static final class Banner extends JWindow {

		private static final long serialVersionUID = 1L;
		private static final int SHADOW = 2; // transparent padding around the outline
		private final boolean translucent;
		private final Color fill;
		private final Color edge;
		private float alpha;
		private Timer fader;
		private Timer hold;
		private boolean closing;
		private Runnable cleanup;
		private static Banner current;
		private final boolean lightBg;

		Banner(final Window owner, final String msg, final Color bg, final Color fg, final boolean translucent) {
			super(owner);
			this.translucent = translucent;
			lightBg = (bg.getRed() + bg.getGreen() + bg.getBlue()) > 3 * 128;
			fill = new Color(bg.getRed(), bg.getGreen(), bg.getBlue(), translucent ? 235 : 255);
			edge = new Color(fg.getRed(), fg.getGreen(), fg.getBlue(), lightBg ? 60 : 80);
			alpha = translucent ? 0f : 1f;
			setType(Window.Type.POPUP);
			setFocusableWindowState(false);
			setBackground(translucent ? new Color(0, 0, 0, 0) : bg);
			final JLabel label = new JLabel(msg);
			label.setForeground(fg);
			label.setHorizontalAlignment(SwingConstants.CENTER);
			if (!msg.regionMatches(true, 0, "<html", 0, 5))
				label.setFont(label.getFont().deriveFont(label.getFont().getSize2D() * 1.3f));
			final int padH = label.getFontMetrics(label.getFont()).stringWidth("XXX");
			final int padV = padH / 2;
			label.setBorder(BorderFactory.createEmptyBorder(SHADOW + padV, SHADOW + padH, SHADOW + padV,
					SHADOW + padH));
			final JPanel content = new JPanel(new BorderLayout()) {
				private static final long serialVersionUID = 1L;
				@Override
				public void paint(final Graphics g) {
					final Graphics2D g2 = (Graphics2D) g.create();
					g2.setComposite(AlphaComposite.SrcOver.derive(Math.max(0f, Math.min(1f, alpha))));
					super.paint(g2);
					g2.dispose();
				}
				@Override
				protected void paintComponent(final Graphics g) {
					final Graphics2D g2 = (Graphics2D) g.create();
					g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
					final int arc = UIScale.scale(18);
					final int w = getWidth() - 2 * SHADOW;
					final int h = getHeight() - 2 * SHADOW;
					g2.setColor(fill);
					g2.fillRoundRect(SHADOW, SHADOW, w, h, arc, arc);
					g2.setColor(edge);
					g2.drawRoundRect(SHADOW, SHADOW, w - 1, h - 1, arc, arc);
					g2.dispose();
				}
			};
			content.setOpaque(false);
			content.add(label, BorderLayout.CENTER);
			setContentPane(content);
			pack();
		}

		void display(final Component parent, final int position, final boolean dismissOnMove, final int timeout) {
			final Window owner = getOwner();
			final MouseAdapter parentListener = new MouseAdapter() {
				@Override
				public void mousePressed(final MouseEvent e) {
					dismiss();
				}
			};
			final ComponentAdapter ownerListener = new ComponentAdapter() {
				@Override
				public void componentMoved(final ComponentEvent e) {
					closeNow();
				}
				@Override
				public void componentHidden(final ComponentEvent e) {
					closeNow();
				}
			};
			// another window (e.g., the console) taking over: do not float above it
			final WindowAdapter focusListener = new WindowAdapter() {
				@Override
				public void windowDeactivated(final WindowEvent e) {
					closeNow();
				}
				@Override
				public void windowIconified(final WindowEvent e) {
					closeNow();
				}
			};
			parent.addMouseListener(parentListener);
			if (owner != null) {
				owner.addComponentListener(ownerListener);
				owner.addWindowListener(focusListener);
			}
			getContentPane().addMouseListener(new MouseAdapter() {
				@Override
				public void mousePressed(final MouseEvent e) {
					dismiss();
				}
			});
			cleanup = () -> {
				parent.removeMouseListener(parentListener);
				if (owner != null) {
					owner.removeComponentListener(ownerListener);
					owner.removeWindowListener(focusListener);
				}
			};
			// place relative to parent
			final Point p = parent.getLocationOnScreen();
			final Dimension d = getSize();
			final int m = UIScale.scale(24) - SHADOW;
			final boolean west = position == SwingConstants.WEST || position == SwingConstants.NORTH_WEST
					|| position == SwingConstants.SOUTH_WEST;
			final boolean east = position == SwingConstants.EAST || position == SwingConstants.NORTH_EAST
					|| position == SwingConstants.SOUTH_EAST;
			final boolean north = position == SwingConstants.NORTH || position == SwingConstants.NORTH_EAST
					|| position == SwingConstants.NORTH_WEST;
			final boolean south = position == SwingConstants.SOUTH || position == SwingConstants.SOUTH_EAST
					|| position == SwingConstants.SOUTH_WEST;
			final int x = (west) ? p.x + m : (east) ? p.x + parent.getWidth() - d.width - m
					: p.x + (parent.getWidth() - d.width) / 2;
			final int y = (north) ? p.y + m : (south) ? p.y + parent.getHeight() - d.height - m
					: p.y + (parent.getHeight() - d.height) / 2;
			setLocation(x, y);
			// only one banner at a time: translucent banners would otherwise stack
			if (current != null) current.closeNow();
			current = this;
			setVisible(true);
			animate(1f, null);
			hold = new Timer(timeout, e -> dismiss());
			hold.setRepeats(false);
			hold.start();
		}

		private void animate(final float target, final Runnable done) {
			if (fader != null) fader.stop();
			if (!translucent) {
				alpha = target;
				if (done != null) done.run();
				return;
			}
			fader = new Timer(15, null);
			fader.addActionListener(e -> {
				alpha = (target > alpha) ? Math.min(target, alpha + 0.12f) : Math.max(target, alpha - 0.12f);
				repaint();
				if (alpha == target) {
					fader.stop();
					if (done != null) done.run();
				}
			});
			fader.start();
		}

		void dismiss() {
			if (closing) return;
			closing = true;
			if (hold != null) hold.stop();
			if (cleanup != null) cleanup.run();
			animate(0f, this::closeNow);
		}

		void closeNow() {
			closing = true;
			if (hold != null) hold.stop();
			if (fader != null) fader.stop();
			if (cleanup != null) cleanup.run();
			dispose();
			if (current == this) current = null;
		}
	}

	public static void addTooltip(final JComponent c, final String text) {
		final int length = c.getFontMetrics(c.getFont()).stringWidth(text);
		final String tooltipText = (text.startsWith("<html")
				? text
				: "<html>" + ((length > 500) ? "<body><div style='width:500;'>" : "") + text);
		if (c instanceof JPanel) {
			for (final Component cc : c.getComponents()) {
				if (cc instanceof JComponent)
					((JComponent) cc).setToolTipText(tooltipText);
			}
		} else {
			c.setToolTipText(tooltipText);
		}
	}

	/** Prefix of text built by {@link Text#htmlLines(String...)}: its fixed width is replaced by a parent-based one */
	private static final String HTML_LINES_PREFIX = "<html><body><div style='width:";

	private JLabel getLabel(final String text) {
		if (text != null && text.startsWith(HTML_LINES_PREFIX)) {
			return new JLabel(getWrappedText(null, text));
		}
		if (text == null || text.startsWith("<")) {
			return new JLabel(text);
		}
		else {
			final JLabel label = new JLabel();
			label.setText(getWrappedText(label, text));
			return label;
		}
	}

	private String getWrappedText(final JComponent c, final String text) {
		final int max;
		if (parent == null) {
			max = 600;
		} else {
			// Cap at half the screen width so dialogs don't become comically
			// wide when the parent is already quite wide
			final int screenW = parent.getGraphicsConfiguration().getBounds().width;
			max = Math.min(parent.getWidth(), screenW / 3);
		}
		if (text.startsWith(HTML_LINES_PREFIX)) {
			// htmlLines(): replace its default width with one that follows the parent (never narrower than the default)
			final int end = text.indexOf("px;'>", HTML_LINES_PREFIX.length());
			if (end < 0) return text;
			// fit the box to the longest line: short messages stay compact, long ones wrap at the cap
			final JLabel ref = new JLabel();
			final java.awt.FontMetrics fm = ref.getFontMetrics(ref.getFont());
			int widest = 0;
			for (final String line : text.substring(end + "px;'>".length()).split("<br>")) {
				final String plain = line.replaceAll("<[^>]*>", "").replace("&lt;", "<").replace("&gt;", ">")
						.replace("&quot;", "\"").replace("&amp;", "&");
				widest = Math.max(widest, fm.stringWidth(plain));
			}
			final int cap = Math.max(400, max);
			final int width = Math.min(cap, Math.max(200, widest + 10));
			return HTML_LINES_PREFIX + width + text.substring(end);
		}
		return getWrappedText(c, text, max);
	}

	/**
	 * Wraps {@code text} in an HTML {@code <div>} capped at {@code maxWidth}, so a long line wraps onto further lines
	 * instead of being clipped or silently growing its container. No-op if {@code text} already looks like HTML.
	 *
	 * @param c the component the text will be displayed in (used only for font metrics)
	 * @param text the text to wrap
	 * @param maxWidth the maximum width, in pixels, of the wrapped text
	 * @return the (possibly) HTML-wrapped text
	 */
	public static String getWrappedText(final JComponent c, final String text, final int maxWidth) {
		if (text.startsWith("<")) return text; // already HTML
		final int width = c.getFontMetrics(c.getFont()).stringWidth(text);
		return "<html><body><div style='width:" + Math.min(width, maxWidth) + ";'>" + text;
	}

	public void blinkingError(final JComponent blinkingComponent, final String msg) {
		final Color prevColor = blinkingComponent.getForeground();
		final Color flashColor = Colors.errorColor();
		final Timer blinkTimer = new Timer(400, new ActionListener() {

			private int count = 0;
			private static final int MAX_COUNT = 100;
			private boolean on = false;

			@Override
			public void actionPerformed(final ActionEvent e) {
				if (count >= MAX_COUNT) {
					blinkingComponent.setForeground(prevColor);
					((Timer) e.getSource()).stop();
				}
				else {
					blinkingComponent.setForeground(on ? flashColor : prevColor);
					on = !on;
					count++;
				}
			}
		});
		blinkTimer.start();
		if (centeredDialog(msg, "Ongoing Operation", JOptionPane.WARNING_MESSAGE) > Integer.MIN_VALUE) { // Dialog dismissed
			blinkTimer.stop();
		}
		blinkingComponent.setForeground(prevColor);
	}

	public static JLabel shortSmallMsg(final String msg, final boolean enabled) {
		final JLabel label = new JLabel(msg);
		label.putClientProperty(FlatClientProperties.STYLE_CLASS, "small");
		if (!enabled) {
			label.setEnabled(false);
			label.setForeground(IconFactory.disabledColor());
		}
		return label;
	}

	public static JLabel shortSmallMsg(final String msg) {
		return shortSmallMsg(msg, true);
	}

	public static JTextArea longSmallMsg(final String msg, final String svgIconPath, final boolean enabled, final Component parent) {
		final JTextArea ta = (svgIconPath== null) ? new JTextArea() : new SvgBackgroundJTextArea(svgIconPath, enabled);
		ta.setBackground(parent.getBackground());
		ta.setEditable(false);
		ta.setMargin(null);
		ta.setBorder(null);
		ta.setLineWrap(true);
		ta.setWrapStyleWord(true);
		ta.setFocusable(false);
		ta.setEnabled(false);
		ta.putClientProperty(FlatClientProperties.STYLE_CLASS, "small");
		ta.setText(msg);
		return ta;
	}

	public static JTextArea longSmallMsg(final String msg, final Component parent) {
		return longSmallMsg(msg, null, false, parent);
	}

	/** A {@link JTextArea} that paints a leading SVG icon into its background, used by {@link #longSmallMsg}. */
	private static class SvgBackgroundJTextArea extends JTextArea {
		private final FlatSVGIcon svgIcon;
		private final boolean enabled;
		private FlatSVGIcon derivedIcon = null;
		private int derivedIconWidth = 0;
		private float osScale = 1f;

		SvgBackgroundJTextArea(final String svgFileName, boolean enabled) {
			this.svgIcon = new FlatSVGIcon("gui/" + svgFileName);
			this.enabled = enabled;
			// Non-opaque so super.paintComponent does not re-fill the background,
			// allowing the SVG we paint first to remain visible under the text.
			setOpaque(false);
		}

		@Override
		public void addNotify() {
			// Called once when the component joins the hierarchy and font/LAF are set.
			// Compute the derived icon here (not in paintComponent) to avoid feedback
			// loops between icon size, insets, wrapping, and component height
			super.addNotify();
			// osScale = FlatLaF uiScale / AWT device scale
			// It seems that on  macOS and Windows, Java handles HiDPI natively: AWT deviceScale == uiScale,
			// so osScale == 1 and all sizes are already in FlatLaF logical units. On Linux with GDK_SCALE, the OS
			// scales everything _before_(!?) Java sees it: AWT deviceScale stays at 1 while uiScale absorbs
			// the  GDK factor, so sizes become in device pixels and must be divided by osScale to get FlatLaF logical
			// units. FlatSVGIcon.derive() and getInsets() both expect  FlatLaF logical units on the icon side
			osScale = osScale(this);
			final int iconHeight = (int) (getRowHeight() * 3 / osScale);
			final float scale = (float) iconHeight / svgIcon.getIconHeight();
			derivedIconWidth = Math.round(svgIcon.getIconWidth() * scale);
			derivedIcon = svgIcon.derive(derivedIconWidth, iconHeight);
		}

		@Override
		public Insets getInsets() {
			// derivedIconWidth is in FlatLaF logical units; multiply by osScale to convert to Swing layout coordinates.
			// charWidth is also in FlatLaF logical units (it seems GDK_SCALE is already applied on Linux)
			final Insets base = super.getInsets();
			final int gap = (int) (getFontMetrics(getFont()).charWidth('m') * osScale);
			return new Insets(base.top, base.left + (int)(derivedIconWidth * osScale) + gap, base.bottom, base.right);
		}

		@Override
		public void paintComponent(final Graphics g) {
			final Graphics2D g2 = (Graphics2D) g.create();
			try {
				// Fill background manually (super won't, since we're non-opaque)
				g2.setColor(getBackground());
				g2.fillRect(0, 0, getWidth(), getHeight());
				// Paint the pre-computed icon, then let super draw text on top
				if (derivedIcon != null) {
					if (enabled)
						derivedIcon.paintIcon(this, g2, 0, 0);
					else
						derivedIcon.getDisabledIcon().paintIcon(this, g2, 0, 0);
				}
				super.paintComponent(g2);
			} finally {
				g2.dispose();
			}
		}
	}

	private static final String DOC_URL = "https://imagej.net/plugins/snt/";
	private static final String FORUM_URL = "https://forum.image.sc/tag/snt";
	private static final String CITE_URL = DOC_URL + "faq#how-do-i-cite-snt";
	private static final String DOCTOR_TOOLTIP = "Checks memory, compute, graphics, disk, network and the SNT installation";

	public static JDialog showAboutDialog() {
		final JPanel main = new JPanel(new GridBagLayout());
		final GridBagConstraints logoGbc = new GridBagConstraints();
		logoGbc.gridx = 0;
		logoGbc.gridy = 0;
		logoGbc.anchor = GridBagConstraints.CENTER;
		logoGbc.insets = new Insets(0, 0, 0, 10);
		main.add(SplashScreen.getIconAsAnimatedLabel(), logoGbc);

		// Regular (bordered) button under the logo, to make it stand out from the info rows
		final JButton checkButton = new JButton("Run SNT Doctor...",
				IconFactory.buttonIcon(GLYPH.STETHOSCOPE, IconFactory.secondaryColor(), 1f));
		checkButton.setToolTipText(DOCTOR_TOOLTIP);
		final GridBagConstraints checkGbc = new GridBagConstraints();
		checkGbc.gridx = 0;
		checkGbc.gridy = 1;
		checkGbc.anchor = GridBagConstraints.SOUTH; // aligns with last info row
		checkGbc.insets = new Insets(8, 0, 0, 10);
		main.add(checkButton, checkGbc);

		final JPanel side = new JPanel(new GridBagLayout());
		final GridBagConstraints gbc = defaultGbc();
		final JLabel title = new JLabel(SNTUtils.getReadableVersion());
		SplashScreen.assignStyle(title, 2);
		side.add(title, gbc);
		gbc.gridy++;
		final JLabel subTitle = new JLabel("The Framework for Quantitative Neuroanatomy");
		SplashScreen.assignStyle(subTitle, 1);
		side.add(subTitle, gbc);
		gbc.gridy++;
		side.add(new JLabel(" "), gbc); // spacer
		gbc.gridy++;

		// All info rows below are borderless JButtons (not JLabels styled to look
		// clickable) so they share the same margin/insets and stay left-aligned
		final String details = SNTUtils.getImageJVersion() + " · Java " + System.getProperty("java.version");
		final Icon refIcon = IconFactory.buttonIcon('\ue4e5', true, IconFactory.secondaryColor());
		final JButton ijDetails = infoButton(details, refIcon, refIcon);
		ijDetails.setToolTipText("Click to display detailed system information");
		side.add(ijDetails, gbc);
		gbc.gridy++;

		final int threads = SNTPrefs.getThreads();
		final int cores = Runtime.getRuntime().availableProcessors();
		final JButton coresDetails = infoButton(threads + "/" + cores + " cores", GLYPH.MICROCHIP, refIcon);
		coresDetails.setToolTipText("Threads used by SNT / cores available to the JVM.\nClick to change");
		coresDetails.addActionListener(e -> SNTUtils.getContext().getService(CommandService.class).run(PrefsCmd.class, true));
		side.add(coresDetails, gbc);
		gbc.gridy++;

		final SNTUtils.HeapInfo heapInfo = SNTUtils.getHeapInfo();
		final JButton heapDetails = infoButton(heapInfo.usedMB() + "/" + heapInfo.maxMB() + " MB memory", GLYPH.GAUGE, refIcon);
		heapDetails.setToolTipText("Used/max heap memory.\nClick to open ImageJ's memory monitor");
		heapDetails.addActionListener(e -> {
			try {
				ij.IJ.doCommand("Monitor Memory...");
			} catch (final Throwable ignored) {
				reportTempMsgOnButtonLabel(heapDetails, "Could not run \"Monitor Memory\"...", true);}
		});
		side.add(heapDetails, gbc);
		gbc.gridy++;

		final JButton cacheDetails = infoButton("Cache: calculating...", GLYPH.DATABASE, refIcon);
		cacheDetails.setToolTipText("Click to open\n" + SNTUtils.getCacheDir().getAbsolutePath());
		cacheDetails.addActionListener(e -> {
			try {
				FileChooser.reveal(SNTUtils.getCacheDir());
			} catch (final Throwable ex) {
				reportTempMsgOnButtonLabel(cacheDetails, "Could not reveal cache directory...", true);
			}
		});
		side.add(cacheDetails, gbc);
		gbc.gridy++;

		final JButton gpuDetails = infoButton("Max OpenGL: querying...", GLYPH.CUBE, refIcon);
		side.add(gpuDetails, gbc);
		gbc.gridy++;

		final JButton integrationDetails = infoButton("Integrations: querying...", GLYPH.LINK, refIcon);
		side.add(integrationDetails, gbc);
		gbc.gridy++;

		final GridBagConstraints sideGbc = new GridBagConstraints();
		sideGbc.gridx = 1;
		sideGbc.gridy = 0;
		sideGbc.fill = GridBagConstraints.BOTH;
		sideGbc.weightx = 1.0;
		sideGbc.gridheight = 2; // spans logo and button rows
		main.add(side, sideGbc);

		final JPanel urls = new JPanel(new FlowLayout(FlowLayout.CENTER,0,0));
		urls.add(urlButton("Release Notes", MenuItems.releaseNotesURL(), GLYPH.NEWSPAPER));
		urls.add(urlButton("Documentation", DOC_URL, GLYPH.BOOK_READER));
		urls.add(urlButton("Forum", FORUM_URL, GLYPH.COMMENTS));
		urls.add(urlButton("Source", "https://github.com/morphonets/SNT/", GLYPH.CODE2));
		urls.add(urlButton("Manuscripts", CITE_URL, GLYPH.SCROLL));
		final GridBagConstraints urlsGbc = new GridBagConstraints();
		urlsGbc.gridx = 0;
		urlsGbc.gridy = 2;
		urlsGbc.gridwidth = 2;
		urlsGbc.insets = new Insets(5, 0, 0, 0);
		main.add(urls, urlsGbc);

		final JOptionPane optionPane = new JOptionPane(main, JOptionPane.PLAIN_MESSAGE, JOptionPane.DEFAULT_OPTION,
				null, new Object[0]); // empty options: no OK button
		final JDialog d = optionPane.createDialog("About SNT");
		checkButton.addActionListener(e -> {
			final JDialog sysDialog = showDoctorDialog(d);
			checkButton.setEnabled(false);
			sysDialog.addWindowListener(new WindowAdapter() {
				@Override
				public void windowClosed(final WindowEvent we) {
					checkButton.setEnabled(true);
				}
			});
		});

		new Thread(() -> {
			final String cacheSize = SNTUtils.formatBytes(SNTUtils.getCacheDirSize());
			final GLUtils.Info gpu = GLUtils.getInfo();
			final List<Integration> availableIntegrations = Integration.available();
			SwingUtilities.invokeLater(() -> {
				cacheDetails.setText("Cache: " + cacheSize);
				final StringBuilder integrationList = new StringBuilder();
				for (final Integration i : Integration.values()) {
					if (!integrationList.isEmpty()) integrationList.append("\n");
					integrationList.append(i.getDisplayName()).append(": ")
							.append(availableIntegrations.contains(i) ? "Available" : "Not installed");
				}
				integrationDetails.setText("Integrations: " + availableIntegrations.size() + "/"
						+ Integration.values().length + " available");
				integrationDetails.setToolTipText("<HTML>" +
						integrationList.toString()
								.replaceAll("(?m)^([^:]+):", "<b>$1</b>:")
								.replace("\n", "<br>")
						+ "<br><br>Click to copy to clipboard");
				integrationDetails.addActionListener(e -> {
					GuiUtils.Text.copyToClipboard(integrationList.toString());
					reportTempMsgOnButtonLabel(integrationDetails, "Copied to clipboard!", false);
				});
				if (gpu.available()) {
					final String gpuText = gpu.renderer() + " (OpenGL " + gpu.version() + " max)";
					gpuDetails.setText(gpuText);
					// This is the _best_ context this machine can provide, _not_ necessarily what
					// Viewer3D/BVV are actually running!
					gpuDetails.setToolTipText("<HTML>Best OpenGL context available on this machine.<br>" +
							"Reconstruction Viewer and BigVolumeViewer negotiate their own context<br>" +
							"and may use a different (often lower) version. Click to copy to clipboard");
					gpuDetails.addActionListener(e -> {
						GuiUtils.Text.copyToClipboard(gpu.vendor() + " / " + gpuText);
						reportTempMsgOnButtonLabel(gpuDetails, "Copied to clipboard!", false);
					});
				} else {
					gpuDetails.setText("Max OpenGL: unavailable");
					gpuDetails.setEnabled(false);
				}
				// Content changed after the dialog was packed/shown: JOptionPane's dialog is
				// not resizable by the user, but repacking programmatically still works, and
				// is required here or rows can be squeezed out by the (now stale) fixed size.
				// NB: pack() alone preserves the dialog's current location; do not also call
				// setLocationRelativeTo(), or a user-repositioned dialog would snap back to center.
				d.pack();
			});
		}, "SNT-AboutDialog-Info").start();
		ijDetails.addActionListener(e -> {
			if (Types.load("org.scijava.plugins.commands.debug.SystemInformation") != null) {
				reportTempMsgOnButtonLabel(ijDetails, "Gathering system information... This may take a while.", false);
				SNTUtils.getContext().getService(CommandService.class).run("org.scijava.plugins.commands.debug.SystemInformation", true);
			} else {
				reportTempMsgOnButtonLabel(ijDetails, "System Information command not found!?", true);
			}
			d.pack(); // NB: no setLocationRelativeTo() here, see comment above
		});
		d.setLocationRelativeTo(null);
		d.setVisible(true);
		d.toFront();
		d.setAlwaysOnTop(!d.hasFocus()); // see makeVisible()
		return d;
	}

	/**
	 * Starts {@link SNTDoctor} in a background thread, listing results in a dialog as they become available. The
	 * dialog is returned unshown
	 *
	 * @param owner the dialog's owner (null allowed). If it is a modal dialog, the returned dialog remains interactive
	 *              while it is showing
	 * @return the (non-modal) results dialog
	 */
	public static JDialog doctorDialog(final Window owner) {
		final JTextArea area = new JTextArea(20, SNTDoctor.WRAP_WIDTH + 4);
		final Color backgroundColor = area.getBackground();
		area.setEditable(false);
		area.setBackground(backgroundColor); // keep same background as if area is editable
		area.setFont(new Font(Font.MONOSPACED, Font.PLAIN, area.getFont().getSize()));
		area.setLineWrap(true);
		area.setWrapStyleWord(true);
		area.setText(SNTDoctor.header() + "Checking, please wait...\n\n");
		final JDialog d = new JDialog(owner, "SNT Doctor", Dialog.ModalityType.MODELESS);
		d.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE); // so that windowClosed is fired
		final JButton copy = new JButton(IconFactory.buttonIcon(GLYPH.CLIPBOARD, 1f));
		Buttons.setLeadingText(copy, "Copy to Clipboard ");
		copy.setEnabled(false);
		final JButton prefs = new JButton("SNT Settings...", IconFactory.buttonIcon(GLYPH.OPTIONS, 1f));
		prefs.setToolTipText("Allows for clearing SNT's cache and resetting its preferences to defaults.");
		prefs.addActionListener(e -> {
			try {
				SNTUtils.getContext().getService(org.scijava.command.CommandService.class).run(PrefsCmd.class, true);
			} catch (final Throwable ex) {
				SNTUtils.log("Could not open SNT Preferences: " + ex.getMessage());
			}
		});

		final JToolBar toolbar = new JToolBar();
		toolbar.add(prefs);
		toolbar.addSeparator();
		toolbar.add(Box.createHorizontalGlue());
		toolbar.add(copy);
		toolbar.addSeparator();
		final JPopupMenu reportMenu = new JPopupMenu();
		final JButton report = Buttons.OptionsButton(GLYPH.BUG, 1f, reportMenu);
		Buttons.setLeadingText(report, "Report Issue ");
		report.setToolTipText("<HTML>Copies the report to the clipboard and opens a public page to post it.<br>"
				+ "Requires a free account. Review the report for private information (e.g., file paths) first");
		report.setEnabled(false);
		final String[] reportText = new String[1];
		reportMenu.add(doctorReportItem(report, "On the Image.sc Forum", GLYPH.COMMENTS,
				"https://forum.image.sc/new-topic?tags=snt&body="
						+ URLEncoder.encode("Paste SNT Doctor report here:\n\n", StandardCharsets.UTF_8).replace("+", "%20"),
				reportText));
		reportMenu.add(doctorReportItem(report, "On GitHub", GLYPH.CODE2,
				"https://github.com/morphonets/SNT/issues/new?template=bug_report.md", reportText));
		toolbar.add(report);
		final JPanel main = new JPanel(new BorderLayout(0, 0));
		main.add(new JScrollPane(area), BorderLayout.CENTER);
		main.add(toolbar, BorderLayout.SOUTH);
		d.setContentPane(main);
		d.getRootPane().putClientProperty("Window.style", "small");
		d.pack();
		new Thread(() -> {
			String text;
			try {
				text = SNTDoctor.run(r -> SwingUtilities.invokeLater(() -> area.append(r + "\n\n"))).toString();
			} catch (final Throwable t) {
				text = SNTDoctor.header() + "SNT Doctor could not be completed: " + t + "\n";
			}
			final String finalText = text;
			SwingUtilities.invokeLater(() -> {
				area.setText(finalText);
				area.setCaretPosition(0);
				reportText[0] = finalText;
				copy.addActionListener(e -> {
					GuiUtils.Text.copyToClipboard(doctorReportMarkdown(finalText));
					reportTempMsgOnButtonLabel(copy, "Copied!", false);
				});
				copy.setEnabled(true);
				report.setEnabled(true);
			});
		}, "SNT-Doctor").start();
		return d;
	}

	/** Report as a collapsed block for GitHub/forum posts (blank line after summary is needed by markdown) */
	private static String doctorReportMarkdown(final String report) {
		return "<details>\n<summary>SNT Doctor report</summary>\n\n```\n" + report.stripTrailing()
				+ "\n```\n\n</details>\n";
	}

	private static JMenuItem doctorReportItem(final AbstractButton anchor, final String label, final GLYPH glyph,
			final String url, final String[] reportText) {
		final JMenuItem mi = new JMenuItem(label, IconFactory.menuIcon(glyph));
		mi.addActionListener(e -> {
			if (reportText[0] != null) {
				GuiUtils.Text.copyToClipboard(doctorReportMarkdown(reportText[0]));
				reportTempMsgOnButtonLabel(anchor, "Report copied. Paste it in the form", false);
			}
			openURL(url);
		});
		return mi;
	}

	private static JDialog doctorInstance;

	/**
	 * Shows the SNT Doctor, reusing the window if it is already open. Unlike {@link #doctorDialog(Window)}, at most
	 * one instance is open at a time
	 *
	 * @param owner the dialog's owner (null allowed)
	 * @return the (non-modal) results dialog
	 */
	public static synchronized JDialog showDoctorDialog(final Window owner) {
		if (doctorInstance != null && doctorInstance.isDisplayable()) {
			doctorInstance.toFront();
			return doctorInstance;
		}
		final JDialog d = doctorDialog(owner);
		doctorInstance = d;
		d.addWindowListener(new WindowAdapter() {
			@Override
			public void windowClosed(final WindowEvent we) {
				synchronized (GuiUtils.class) {
					if (doctorInstance == d) doctorInstance = null;
				}
			}
		});
		d.setLocationRelativeTo(owner);
		d.setVisible(true);
		d.toFront();
		return d;
	}

	private static void reportTempMsgOnButtonLabel(final AbstractButton button, final String msg, final boolean error) {
		final Color color = button.getForeground();
		final String text = button.getText();
		button.setForeground((error) ? Colors.errorColor() : Colors.infoColor());
		button.setText(msg);
		new Timer(1500, e2 -> {
			button.setForeground(color);
			button.setText(text);
		}).start();
	}

	/** Borderless, zero-margin, left-aligned icon+text button used for the About dialog's info rows */
	private static JButton infoButton(final String text, final Icon icon, final Icon refIcon) {
		final JButton button = new JButton(text, IconFactory.fixedWidthIcon(icon, refIcon));
		button.setForeground(IconFactory.secondaryColor());
		Buttons.makeBorderless(button);
		button.setHorizontalAlignment(SwingConstants.LEFT);
		button.setMargin(new Insets(0, 0, 0, 0));
		return button;
	}

	private static JButton infoButton(final String text, final GLYPH glyph, final Icon refIcon) {
		return infoButton(text, IconFactory.buttonIcon(glyph, IconFactory.secondaryColor(), 1f), refIcon);
	}

	/** Borderless icon+text button that opens {@code url} when clicked */
	private static JButton urlButton(final String label, final String url, final GLYPH glyph) {
		final Color c = SNTColor.average(List.of(IconFactory.defaultColor(), IconFactory.selectedColor()));
		final JButton button = new JButton(label, IconFactory.buttonIcon(glyph, c, 1f));
		button.setForeground(c);
		Buttons.makeBorderless(button);
		button.addActionListener(e -> openURL(url));
		return button;
	}

	public void showDirectory(final File file) {
		try {
			FileChooser.reveal(file);
		} catch (final Exception ignored) {
			error((file == null || file.getAbsolutePath().isEmpty()) ? "Directory does not seem to be accessible." : "Could not access\n" + file.getAbsolutePath());
		}
	}

	/* Static methods */
	public static <T> String toString(final Iterable<T> iterable) {
		if (iterable == null) {
			return "";
		}
		final Iterator<T> i = iterable.iterator();
		if (!i.hasNext()) {
			return "";
		}
		final StringBuilder sb = new StringBuilder();
		while (true) {
			final T t = i.next();
			sb.append(t);
			if (!i.hasNext()) {
				return sb.toString();
			}
			sb.append(", ");
		}
	}

	public static float uiFontSize() {
		try {
			return UIManager.getFont("defaultFont").getSize2D();
		} catch (final Exception e) {
			return 16;
		}
	}

	/**
	 * Returns the effective UI scale factor for the current display environment,
	 * accounting for HiDPI displays and user-configured scaling.
	 * <p>
	 * The detection strategy is:
	 * <ol>
	 * <li>FlatLaf's {@code UIScale.getUserScaleFactor()}the most reliable
	 * source when FlatLaf is active, as it combines OS-level DPI with any user
	 * overrides</li>
	 * <li>AWT's {@code GraphicsConfiguration.getDefaultTransform().getScaleX()},
	 * the platform-level fallback</li>
	 * <li>{@code ij.Prefs.getGuiScale()}: last resort</li>
	 * </ol>
	 *
	 * @return the scale factor (1.0 = no scaling, 2.0 = 200%, etc.)
	 */
	public static double uiScale() {
		try {
			final float flatScale = UIScale.getUserScaleFactor();
			if (flatScale > 0 && flatScale != 1.0f)
				return flatScale;
		} catch (final Exception ignored) {
			// FlatLaf not initialized
		}
		try {
			final double awtScale = GraphicsEnvironment.getLocalGraphicsEnvironment()
					.getDefaultScreenDevice()
					.getDefaultConfiguration()
					.getDefaultTransform()
					.getScaleX();
			if (awtScale > 0)
				return awtScale;
		} catch (final Exception ignored) {
			// headless or no screen
		}
		return Math.max(1.0, ij.Prefs.getGuiScale());
	}

	/**
	 * Zooms an (unmagnified) image canvas in to the largest IJ zoom level that keeps its image within a fraction of the
	 * shorter side of the screen, e.g., to give a small preview window a usable initial size. Never zooms out below 1.
	 *
	 * @param ic          the canvas to zoom, typically one just attached to a new window
	 * @param screenFraction the maximum extent of the image relative to the shorter side of the screen (e.g., 0.55)
	 * @param maxMagnification the highest magnification allowed
	 */
	public static void zoomToScreenFraction(final ij.gui.ImageCanvas ic, final double screenFraction,
			final double maxMagnification) {
		zoomToScreenFraction(ic, screenFraction, maxMagnification, 0);
	}

	/**
	 * Same as {@link #zoomToScreenFraction(ij.gui.ImageCanvas, double, double)}, but guarantees a minimum canvas width.
	 * The minimum takes precedence over the screen fraction, but never over the maximum magnification.
	 *
	 * @param minWidth the minimum width of the displayed image, in pixels (0 for none)
	 */
	public static void zoomToScreenFraction(final ij.gui.ImageCanvas ic, final double screenFraction,
			final double maxMagnification, final int minWidth) {
		final Rectangle screen = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
		final double maxSize = screenFraction * Math.min(screen.width, screen.height);
		final ij.ImagePlus imp = ic.getImage();
		final int size = Math.max(imp.getWidth(), imp.getHeight());
		ic.setMagnification(1);
		ic.unzoom();
		for (int i = 0; i < 8; i++) {
			final double current = ic.getMagnification();
			final double next = ij.gui.ImageCanvas.getHigherZoomLevel(current);
			if (next > maxMagnification || next * size > maxSize) break;
			ic.zoomIn(ic.getWidth() / 2, ic.getHeight() / 2);
			if (ic.getMagnification() <= current) break; // zoom was capped
		}
		for (int i = 0; i < 8 && imp.getWidth() * ic.getMagnification() < minWidth; i++) {
			final double current = ic.getMagnification();
			if (ij.gui.ImageCanvas.getHigherZoomLevel(current) > maxMagnification) break;
			ic.zoomIn(ic.getWidth() / 2, ic.getHeight() / 2);
			if (ic.getMagnification() <= current) break;
		}
	}

	/**
	 * Returns the OS-level scale factor that is NOT already accounted for by Java's HiDPI awareness.
	 * <p>
	 * On macOS and Windows, Java intercepts HiDPI natively: so this returns 1.0. On Linux with GDK_SCALE, the OS seems
	 * to scale everything before Java sees it: AWT/Swing stay at 1.0 scaling while {@link #uiScale()} absorbs the GDK
	 * factor, so font sizes, etc.  are in device pixels and must be divided by the returned value to reach FlatLaF
	 * logical units.
	 * </p>
	 * Uses the default screen device; prefer {@link #osScale(Component)} when a
	 * component is available so multi-monitor setups are handled correctly.
	 */
	public static float osScale() {
		try {
			final double deviceScale = GraphicsEnvironment.getLocalGraphicsEnvironment()
					.getDefaultScreenDevice()
					.getDefaultConfiguration()
					.getDefaultTransform()
					.getScaleX();
			return (float) (uiScale() / Math.max(1.0, deviceScale));
		} catch (final Exception ignored) {
			return 1f;
		}
	}

	/**
	 * Component-aware variant of {@link #osScale()}: uses the component's own
	 * {@link java.awt.GraphicsConfiguration} so the correct scale is returned on
	 * multi-monitor setups where screens may have different DPI.
	 */
	public static float osScale(final Component c) {
		if (c == null) return osScale();
		try {
			final java.awt.GraphicsConfiguration gc = c.getGraphicsConfiguration();
			if (gc == null) return osScale();
			final double deviceScale = gc.getDefaultTransform().getScaleX();
			return (float) (uiScale() / Math.max(1.0, deviceScale));
		} catch (final Exception ignored) {
			return 1f;
		}
	}

	/**
	 * Registers one more caller that wants the loading splash screen open, showing it if it is not already showing.
	 * Calls nest: the splash is only actually closed once every {@code initSplashScreen()} has been matched by a
	 * {@link #closeSplashScreen()}.
	 * handled here
	 */
	public static void initSplashScreen() {
		SplashScreen.open();
	}

	/**
	 * Updates the loading splash screen's status text. Does nothing if the splash screen is not currently showing
	 *
	 * @param message the new status text
	 */
	public static void setSplashMessage(final String message) {
		SplashScreen.updateStatus(message);
	}

	/**
	 * Switches the loading splash screen to (or back from) its wider "SNT Stream" layout, for callers that will post
	 * longer, dynamic status messages via {@link #setSplashMessage(String)}. Does nothing if the splash screen is not
	 * currently showing
	 *
	 * @param streamMode true for the wide "SNT Stream" layout, false for the default one
	 */
	public static void setSplashStreamMode(final boolean streamMode) {
		SplashScreen.updateStreamMode(streamMode);
	}

	/**
	 * Releases one registration made by {@link #initSplashScreen()}; the splash only actually closes
	 * once every such registration has been released - see {@code SplashScreen#close()}
	 */
	public static void closeSplashScreen() {
		SplashScreen.close();
	}

	public static void addSeparator(final JComponent component,
									final String heading, final boolean vgap, final GridBagConstraints c) {
		addSeparator(component, leftAlignedLabel(heading, null, true), vgap, c);
	}

	public static void addSeparator(final JComponent component,
									final JLabel label, final boolean vgap, final GridBagConstraints c)
	{
		final int previousTopGap = c.insets.top;
		label.putClientProperty(FlatClientProperties.STYLE_CLASS, "small");
		if (vgap) c.insets.top = component.getFontMetrics(label.getFont()).getHeight();
		final int prevAnchor = c.anchor;
		final int prevFill = c.fill;
		c.anchor = GridBagConstraints.WEST;
		c.fill = GridBagConstraints.NONE;
		component.add(label, c);
		c.anchor = prevAnchor;
		c.fill = prevFill;
		if (vgap) c.insets.top = previousTopGap;
	}

	public static JLabel leftAlignedLabel(final String text, final boolean enabled) {
		return leftAlignedLabel(text, null, enabled);
	}

	public static JLabel leftAlignedLabel(final String text, final String uri,
										  final boolean enabled)
	{
		return leftAlignedLabel(text, uri, null, enabled);
	}

	/**
	 * As {@link #leftAlignedLabel(String, String, boolean)}, but also (or instead of a {@code uri}) running an
	 * in-app action on click -- e.g., for a label that should trigger something within the application, such
	 * as starting a wizard/tour, rather than (or in addition to) opening an external link.
	 *
	 * @param text the label's (HTML-formatted, if applicable) text
	 * @param uri an optional URL to be opened on click, or null
	 * @param action an optional action to be run on click (after {@code uri}, if any, is opened), or null
	 * @param enabled whether the label starts off enabled (a disabled label ignores clicks)
	 */
	public static JLabel leftAlignedLabel(final String text, final String uri, final Runnable action,
										  final boolean enabled)
	{
		final JLabel label = new JLabel(text);
		label.setHorizontalAlignment(SwingConstants.LEFT);
		label.setEnabled(enabled);
		if ((uri != null && Desktop.isDesktopSupported()) || action != null) {
			label.addMouseListener(new MouseAdapter() {
				@Override
				public void mouseEntered(final MouseEvent e) {
					label.setForeground(Colors.LINK_COLOR);
					label.setCursor(new Cursor(Cursor.HAND_CURSOR));
				}

				@Override
				public void mouseExited(final MouseEvent e) {
					label.setForeground(UIManager.getColor("Label.foreground")); // same effect as null?
					label.setCursor(new Cursor(Cursor.DEFAULT_CURSOR));
				}

				@Override
				public void mouseClicked(final MouseEvent e) {
					if (!label.isEnabled()) return;
					if (uri != null && Desktop.isDesktopSupported()) openURL(uri);
					if (action != null) action.run();
				}
			});
		}
		return label;
	}

	/**
	 * Turns a label into a discrete help button: prepends a dimmed help icon that is highlighted (with a hand
	 * cursor) while the label is hovered, and opens {@code uri} when the label is clicked. The text itself is not
	 * restyled
	 *
	 * @param label     the label, whose text is shown to the right of the icon(s)
	 * @param uri       the URL to be opened on click
	 * @param secondary an optional icon shown between the help icon and the text (e.g., a badge). May be null
	 */
	public static void prependHelpIcon(final JLabel label, final String uri, final Icon secondary) {
		final float size = label.getFont().getSize() * .75f;
		final Icon dim = helpHeaderIcon(size, IconFactory.disabledColor(), secondary);
		final Icon lit = helpHeaderIcon(size, Colors.LINK_COLOR, secondary);
		label.setHorizontalTextPosition(SwingConstants.RIGHT);
		label.setIcon(dim);
		label.addMouseListener(new MouseAdapter() {
			@Override
			public void mouseEntered(final MouseEvent e) {
				label.setIcon(lit);
				label.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
			}

			@Override
			public void mouseExited(final MouseEvent e) {
				label.setIcon(dim);
				label.setCursor(Cursor.getDefaultCursor());
			}

			@Override
			public void mouseClicked(final MouseEvent e) {
				if (label.isEnabled()) openURL(uri);
			}
		});
	}

	private static Icon helpHeaderIcon(final float size, final Color color, final Icon secondary) {
		final Icon help = IconFactory.get(GLYPH.QUESTION_CIRCLE, size, color);
		return (secondary == null) ? help : IconFactory.compositeIcon(help, secondary, 3);
	}

	public void searchForum(final String query) {
		String url;
		try {
			url = "https://forum.image.sc/search?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8);
		} catch (final Exception ignored) {
			url = query.trim().replace(" ", "%20");
		}
		openURL(url);
	}

	public static void openURL(final String uri) {
		try {
			Desktop.getDesktop().browse(new URI(uri));
		} catch (IOException | URISyntaxException ex) {
			if (!uri.isEmpty()) {
				final JTextPane f = new JTextPane(); // Error message with selectable text
				f.setContentType("text/html");
				f.setText("<HTML>Web page could not be open. Please visit<br>" + uri + "<br>using your web browser.");
				f.setEditable(false);
				f.setBackground(null);
				f.setBorder(null);
				JOptionPane.showMessageDialog(null, f, "Error", JOptionPane.ERROR_MESSAGE);
			}
		}
	}

	/**
	 * Displays a sorted HTML table of all registered keyboard shortcuts in the
	 * specified inputMaps. Action names are title-cased for readability.
	 *
	 * @param inputMaps  The InputMap(s) to be listed
	 * @param actionMaps If null, all key binding are listed, including those with
	 *                   no corresponding action
	 *                   (e.g. disabled or inherited Swing defaults) will be listed
	 */
	public void showKeyboardShortcuts(final InputMap[] inputMaps, final ActionMap... actionMaps) {
		final java.util.TreeMap<String, String> bindings = new java.util.TreeMap<>();
		for (final InputMap inputMap : inputMaps) {
			final KeyStroke[] keys = inputMap.allKeys();
			if (keys == null) continue;
			for (final KeyStroke ks : keys) {
				final Object actionKey = inputMap.get(ks);
				if (actionKey == null) continue;
				// Keep if registered in at least one of the provided action maps
				if (actionMaps.length > 0) {
					boolean found = false;
					for (final ActionMap am : actionMaps)
						if (am != null && am.get(actionKey) != null) {
							found = true;
							break;
						}
					if (!found) continue;
				}
				final String keyStr = keystrokeToString(ks);
				String actionStr = Text.toTitleCase(actionKey.toString());
				// Strip press/release suffixes so a single key bound to both
				// KEY_PRESSED and KEY_RELEASED shows only one clean entry
				actionStr = actionStr.replaceAll("\\s+(Press(ed)?|Release(d)?)$", "");
				bindings.merge(keyStr, actionStr, (a, b) -> a.equals(b) ? a : b + " (<i>overrides " + a + "</i>)");
			}
		}
		final StringBuilder sb = new StringBuilder();
		sb.append("<html><body>");
		sb.append("<table border='0' cellpadding='3' cellspacing='0'>");
		sb.append("<tr style='font-weight: bold;'><th align='center'>Shortcut</th>")
				.append("<th align='center' style='padding-left:16px'>Action</th></tr>");
		for (final java.util.Map.Entry<String, String> e : bindings.entrySet()) {
			sb.append("<tr>")
					.append("<td><tt>").append(e.getKey()).append("</tt></td>")
					.append("<td style='padding-left:16px'>").append(e.getValue()).append("</td>")
					.append("</tr>");
		}
		sb.append("</table></body></html>");
		showHTMLDialog(sb.toString(), "Keyboard Shortcuts", false);
	}

	/**
	 * Converts a {@link javax.swing.KeyStroke} to a human-readable string.
	 */
	private static String keystrokeToString(final javax.swing.KeyStroke ks) {
		final StringBuilder sb = new StringBuilder();
		final int mod = ks.getModifiers();
		if ((mod & java.awt.event.InputEvent.META_DOWN_MASK) != 0) sb.append("Cmd+");
		if ((mod & java.awt.event.InputEvent.CTRL_DOWN_MASK) != 0) sb.append("Ctrl+");
		if ((mod & java.awt.event.InputEvent.ALT_DOWN_MASK) != 0) sb.append("Alt+");
		if ((mod & java.awt.event.InputEvent.SHIFT_DOWN_MASK) != 0) sb.append("Shift+");
		final int code = ks.getKeyCode();
		if (code != 0) {
			sb.append(java.awt.event.KeyEvent.getKeyText(code));
		} else {
			final char c = ks.getKeyChar();
			if (Character.isUpperCase(c)) {
				// character-based KeyStroke with capital letter implies Shift
				if (!sb.toString().contains("Shift+")) sb.insert(0, "Shift+");
				sb.append(c);
			} else {
				sb.append(Character.toUpperCase(c));
			}
		}
		return sb.toString();
	}

	public static String ctrlKey() {
		return (PlatformUtils.isMac()) ? "Cmd" : "Ctrl";
	}

	public static void setRenderingHints(final Graphics2D g2 ) {
		g2.setRenderingHint( RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON );
		g2.setRenderingHint( RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_NORMALIZE );
		g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
	}

	public static GridBagConstraints defaultGbc() {
		final GridBagConstraints cp = new GridBagConstraints();
		cp.anchor = GridBagConstraints.LINE_START;
		cp.gridwidth = GridBagConstraints.REMAINDER;
		cp.fill = GridBagConstraints.HORIZONTAL;
		cp.insets = new Insets(0, 0, 0, 0);
		cp.weightx = 1.0;
		cp.gridx = 0;
		cp.gridy = 0;
		return cp;
	}

	public static void enableComponents(final java.awt.Container container,
										final boolean enable)
	{
		final Component[] components = container.getComponents();
		for (final Component component : components) {
			if (!(component instanceof JPanel)) component.setEnabled(enable); // otherwise
			// JPanel
			// background
			// will
			// change
			if (component instanceof java.awt.Container) {
				enableComponents((java.awt.Container) component, enable);
			}
		}
	}

	/**
	 * Resizes components so that they all share the same preferred/minimum width (the
	 * largest among them), while each component keeps its own height. Useful to align
	 * icon-driven controls (e.g., dropdown/options buttons) that live in unrelated panels
	 * but whose glyph-dependent widths would otherwise differ slightly
	 *
	 * @param components the components to resize; needs at least two to have an effect
	 */
	public static void ensureSameWidth(final JComponent... components) {
		if (components == null || components.length < 2) return;
		int prefW = 0;
		int minW = 0;
		for (final JComponent c : components) {
			prefW = Math.max(prefW, c.getPreferredSize().width);
			minW = Math.max(minW, c.getMinimumSize().width);
		}
		for (final JComponent c : components) {
			c.setPreferredSize(new Dimension(prefW, c.getPreferredSize().height));
			c.setMinimumSize(new Dimension(minW, c.getMinimumSize().height));
		}
	}

	public static String micrometer() {
		return "µm";
	}

	/**
	 * Returns a more human-readable representation of a length in micrometers.
	 * <p>
	 * E.g., scaledMicrometer(0.01,1) returns "1.0nm"
	 * </p>
	 *
	 * @param umLength the length in micrometers
	 * @param digits the number of output decimals
	 * @return the scaled unit
	 */
	@SuppressWarnings("unused")
	public static String scaledMicrometer(final double umLength, final int digits) {
		String symbol = "";
		double length = 0;
		if (umLength < 0.0001) {
			length = umLength * 10000;
			symbol = "Å";
		}
		if (umLength < 1) {
			length = umLength * 1000;
			symbol = "nm";
		}
		else if (umLength < 1000) {
			length = umLength;
			symbol = micrometer();
		}
		else if (umLength > 1000 && umLength < 10000) {
			length = umLength / 1000;
			symbol = "mm";
		}
		else if (umLength > 10000 && umLength < 1000000) {
			length = umLength / 10000;
			symbol = "cm";
		}
		else if (umLength > 1000000000) {
			length = umLength / 1000000000;
			symbol = "km";
		}
		else if (umLength > 1000000) {
			length = umLength / 1000000;
			symbol = "m";
		}
		return SNTUtils.formatDouble(length, digits) + symbol;
	}

	public static void errorPrompt(final String msg) {
		errorPrompt(msg, false);
	}

	public static void errorPrompt(final String msg, final boolean centeredOnScreen) {
		final GuiUtils guiUtils = (centeredOnScreen) ? new GuiUtils(null) : new GuiUtils();
		guiUtils.error(msg, "SNT v" + SNTUtils.VERSION);
	}

	/**
	 * Explains that HDF5 file locking is unsupported by the file system of the file being opened, and offers a
	 * button that copies the (single-line) command that disables it to the clipboard
	 */
	public static void hdf5LockingPrompt() {
		final String cmd = BigDataUtils.hdf5LockingCommand();
		final boolean copy = new GuiUtils(null).getConfirmation("The file could not be opened because its file "
				+ "system (typically a network share) does not support the file locking requested by HDF5. "
				+ BigDataUtils.hdf5LockingInstructions() + ": " + cmd, "SNT v" + SNTUtils.VERSION,
				"Copy Command", "Close");
		if (copy) Text.copyToClipboard(cmd);
	}

	/**
	 * Rewrites a common network-connectivity exception (unknown host, refused/timed-out connection)
	 * into a short, user-facing message, instead of the exception's own message, which for e.g.
	 * {@link java.net.UnknownHostException} is just the bare, unexplained hostname. Falls back to {@code
	 * t.getMessage()} for anything else.
	 *
	 * @param t the exception to inspect (its cause chain is also walked)
	 * @return a friendly message describing {@code t}
	 */
	public static String friendlyErrorMessage(final Throwable t) {
		for (Throwable cause = t; cause != null; cause = cause.getCause()) {
			if (cause instanceof java.net.UnknownHostException)
				return "Could not reach '" + cause.getMessage() + "' - check your internet connection";
			if (cause instanceof java.net.ConnectException || cause instanceof java.net.SocketTimeoutException)
				return "Could not connect to the remote server - check your internet connection";
			if (cause instanceof java.nio.file.AccessDeniedException)
				return "Access denied to '" + cause.getMessage() + "' - check that the folder is writable";
			if (cause instanceof java.io.IOException && cause.getMessage() != null
					&& cause.getMessage().toLowerCase().matches("(?s).*(no space left|not enough space).*"))
				return "The disk is full (" + cause.getMessage() + ")";
			if (cause instanceof OutOfMemoryError)
				return "Not enough memory. Closing other images or increasing the memory available to Java may help. "
						+ SNTUtils.doctorHint();
		}
        assert t != null;
        return (t.getMessage() == null) ? t.getClass().getSimpleName() : t.getMessage();
	}

	public static JFileChooser getDnDFileChooser() {
		final FileChooser fileChooser = new FileChooser();
		fileChooser.setAcceptAllFileFilterUsed(true);
		fileChooser.setCurrentDirectory(SNTPrefs.lastKnownDir());
		new FileDrop(fileChooser, files -> {
			if (files.length == 0) { // Is this even possible?
				fileChooser.error("Dropped file(s) not recognized.");
				return;
			}
			// see ij.io.DragAndDropHandler
			final File firstFile = files[0];
			if (fileChooser.isMultiSelectionEnabled()) {
				final File dir = (firstFile.isDirectory()) ? firstFile : firstFile.getParentFile();
				fileChooser.setCurrentDirectory(dir);
				fileChooser.setSelectedFiles(files);
			} else {
				if (fileChooser.getFileSelectionMode() == JFileChooser.DIRECTORIES_ONLY && !firstFile.isDirectory())
					fileChooser.setCurrentDirectory(firstFile.getParentFile());
				if (fileChooser.getDialogType() == JFileChooser.SAVE_DIALOG && firstFile.isDirectory())
					fileChooser.setCurrentDirectory(firstFile);
				else
					fileChooser.setSelectedFile(firstFile);
			}
			fileChooser.rescanCurrentDirectory();
		});
		return fileChooser;
	}


	public static void showHTMLDialog(final String msg, final String title) {
		SwingUtilities.invokeLater(() -> new GuiUtils(null).htmlOptionPane(msg, title, false));
	}

	public JDialog showHTMLDialog(final String msg, final String title, final boolean modal) {
		return htmlOptionPane(msg, title, modal);
	}

	public boolean yesNoHTMLDialog(final String htmlMsg, final String title,
								   final String yesLabel, final String noLabel) {
		return yesNoDialog(new Object[]{ScrollPanes.create(htmlEditorPane(htmlMsg))}, title,
				new String[]{yesLabel, noLabel}, JOptionPane.PLAIN_MESSAGE) == JOptionPane.YES_OPTION;
	}

	public void combineSNTChartPrompt() {

		class CombineGUI implements DocumentListener {

			final JTextField colField;
			final JTextField rowField;
			final JList<String> titles;
			final JCheckBox checkbox;
			final JTextField titleField;
			final Map<String, SNTChart> charts;

			boolean pauseSyncFields;
			private int nRows;
			private int nCols;

			CombineGUI(final Collection<SNTChart> inputCharts) {
				charts = new TreeMap<>((a, b) -> {
					try {
						return Integer.valueOf(a.split(". ")[0]).compareTo(Integer.valueOf(b.split(". ")[0]));
					} catch (final Exception ignored) {
						return a.compareTo(b);
					}
				});
				int idx = 1;
				for (final SNTChart c : inputCharts) {
					if (!c.isCombined()) {
						// index ensures charts with repeated titles are not excluded
						charts.put(String.format("%d. %s", idx++, c.getTitle()), c);
					}
				}
				colField = intField();
				rowField = intField();
				titles = getJList(charts.keySet().toArray(new String[0]), null);
				checkbox = new JCheckBox("Label panels", false);
				titleField = new JTextField();
				Fields.addClearButton(titleField);
				Fields.addPlaceholder(titleField, "Combined Charts");
			}

			JTextField intField() {
				final NumberFormat format = NumberFormat.getIntegerInstance();
				format.setGroupingUsed(false);
				final NumberFormatter formatter = new NumberFormatter(format);
				formatter.setMinimum(1);
				formatter.setMaximum(charts.size());
				//formatter.setAllowsInvalid(false);
				final JFormattedTextField field = new JFormattedTextField(formatter);
				field.setColumns(5);
				field.getDocument().addDocumentListener(this);
				return field;
			}

			JPanel panel() {
				final JPanel contentPane = new JPanel(new GridBagLayout());
				final GridBagConstraints c = defaultGbc();
				c.fill = GridBagConstraints.HORIZONTAL;
				c.gridwidth = 1;
				contentPane.add(leftAlignedLabel("Title for montage:", true), c);
				++c.gridy;
				contentPane.add(titleField, c);
				++c.gridy;
				contentPane.add(leftAlignedLabel("Charts to be combined:", true), c);
				++c.gridy;
				contentPane.add(ScrollPanes.create(titles), c);
				++c.gridy;
				contentPane.add(leftAlignedLabel("Montage Layout:", true), c);
				++c.gridy;
				final JPanel panel1 = new JPanel();
				panel1.add(new JLabel("No. columns:"));
				panel1.add(colField);
				panel1.add(new JLabel("No rows:"));
				panel1.add(rowField);
				contentPane.add(panel1, c);
				++c.gridy;
				contentPane.add(checkbox, c);
				return contentPane;
			}

			int parseInt(final JTextField field) {
				try {
					return Math.max(1, Integer.parseInt(field.getText()));
				} catch (final NumberFormatException e) {
					return 1;// NumberFormatter ensures this never happens
				}
			}

			void updateFields(final DocumentEvent e) {
				pauseSyncFields = true;
				int n = titles.getSelectedIndices().length;
				if (n == 0)
					n = charts.size();
				if (e.getDocument() == rowField.getDocument()) { // rows is being set: Adjust cols
					nRows = parseInt(rowField);
					nCols = Math.max(1, (int) Math.ceil((double) n / nRows));
					colField.setText("" + nCols);
				} else { // cols are being set: Adjust rows
					nCols = parseInt(colField);
					nRows = Math.max(1, (int) Math.ceil((double) n / nCols));
					rowField.setText("" + nRows);
				}
				pauseSyncFields = false;
			}

			void prompt() {
				nCols = Math.max(1, (int) Math.floor(Math.sqrt(charts.size())));
				nRows = Math.max(1, (int) Math.ceil((double) charts.size() / nCols));
				colField.setText("" + nCols);
				rowField.setText("" + nRows);
				final int result = JOptionPane.showConfirmDialog(parent, panel(), "Make Chart Montage",
						JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
				if (result == JOptionPane.OK_OPTION) {
					final double rows = Fields.extractDouble(rowField);
					final double cols = Fields.extractDouble(rowField);
					if (Double.isNaN(rows) || rows <= 0 || Double.isNaN(cols) || cols <= 0) {
						error("No. of columns and no. of rows must > 0.");
						return;
					}
					final Collection<SNTChart> selection = (titles.getSelectedIndices().length == 0) ? charts.values()
							: charts.entrySet().stream()
							.filter(entry -> titles.getSelectedValuesList().contains(entry.getKey()))
							.map(Map.Entry::getValue).collect(Collectors.toList());
					if (selection.isEmpty()) {
						error("No charts selected from list.");
						return;
					}
					SNTChart.combine(selection, titleField.getText(), (int) rows, (int) cols, checkbox.isSelected()).show();
				}
			}

			@Override
			public void insertUpdate(final DocumentEvent e) {
				if (!pauseSyncFields)
					updateFields(e);
			}

			@Override
			public void removeUpdate(final DocumentEvent e) {
				if (!pauseSyncFields)
					updateFields(e);
			}

			@Override
			public void changedUpdate(final DocumentEvent e) {
				if (!pauseSyncFields)
					updateFields(e);
			}
		}

		final List<SNTChart> charts = SNTChart.openCharts().stream().filter(c -> !c.isCombined())
				.collect(Collectors.toList());
		if (charts.size() < 2) {
			error("No charts available: Either no other charts are currently open,"
					+ " or displayed ones cannot be merged. Make sure that at  least"
					+ " two single charts (histogram, plot, etc.) are open and retry.");
		} else {
			new CombineGUI(charts).prompt();
		}
	}

	public static void drawDragAndDropPlaceHolder(final Component component, final Graphics2D g) {
		final Font font = g.getFont().deriveFont(g.getFont().getSize2D() * 1.2f);
		final int HEIGHT = component.getFontMetrics(font).getHeight() * 5; // 5 lines
		final int GAP = component.getFontMetrics(font).stringWidth("W");
		if (component.getHeight() < HEIGHT || component.getWidth() < HEIGHT) return;
		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
		g.setColor(IconFactory.disabledColor());
		g.setStroke(new BasicStroke(1.0f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, GAP/2.5f, new float[] { GAP/2.5f },
				0.0f));
		final RoundRectangle2D.Double rect = new RoundRectangle2D.Double(GAP, component.getHeight() - GAP * 4 - HEIGHT,
				component.getWidth() - 1 - GAP * 2, HEIGHT, GAP * 2, GAP * 2);
		g.draw(rect);
		final String text = "Drag Files Here";
		final FontMetrics metrics = g.getFontMetrics(font);
		final double x = rect.getX() + (rect.getWidth() - metrics.stringWidth(text)) / 2;
		final double y = rect.getY() + ((rect.getHeight() - metrics.getHeight()) / 2) + metrics.getAscent();
		g.setFont(font);
		g.drawString(text, (int) x, (int) y);
	}

	public static JTabbedPane getTabbedPane() {
		final JTabbedPane tabbedPane = new JTabbedPane(JTabbedPane.TOP);
		tabbedPane.putClientProperty("JTabbedPane.tabRotation", "auto");
		tabbedPane.putClientProperty("JTabbedPane.tabWidthMode", "compact");
		tabbedPane.putClientProperty("JTabbedPane.tabAreaAlignment", "fill");
		tabbedPane.putClientProperty("JTabbedPane.hideTabAreaWithOneTab", true);
		tabbedPane.setTabLayoutPolicy(JTabbedPane.SCROLL_TAB_LAYOUT);
		final JPopupMenu popup = new JPopupMenu();
		tabbedPane.setComponentPopupMenu(popup);
		// Menu items are re-synced with the pane's state whenever the popup opens,
		// since callers may change the pane programmatically (e.g., setTabPlacement())
		final java.util.Map<String, JCheckBoxMenuItem> placementItems = new java.util.LinkedHashMap<>();
		final java.util.Map<String, JCheckBoxMenuItem> styleItems = new java.util.LinkedHashMap<>();
		final java.util.Map<String, JCheckBoxMenuItem> layoutItems = new java.util.LinkedHashMap<>();
		final boolean[] syncing = { false }; // true while items are being synced (listeners must not re-apply)

		// layout
		MenuItems.addSeparator(popup, "Tab Layout:");
		ButtonGroup group = new ButtonGroup();
		for (final String option : new String[]{"Compact", "Relaxed"}) {
			final JCheckBoxMenuItem jcbmi = new JCheckBoxMenuItem(option, "Compact".equals(option));
			jcbmi.addItemListener(e -> {
				if (syncing[0]) return;
				if ("Relaxed".equals(option)) {
					tabbedPane.putClientProperty("JTabbedPane.tabIconPlacement", SwingConstants.TOP);
				} else {
					tabbedPane.putClientProperty("JTabbedPane.tabIconPlacement", SwingConstants.LEFT);
				}
			});
			group.add(jcbmi);
			popup.add(jcbmi);
			layoutItems.put(option, jcbmi);
		}
		// Contrast
		MenuItems.addSeparator(popup, "Tab Style:");
		group = new ButtonGroup();
		for (final String option : new String[]{"card", "underlined"}) {
			final JCheckBoxMenuItem jcbmi = new JCheckBoxMenuItem(StringUtils.capitalize(option), "underlined".equals(option));
			jcbmi.addItemListener(e -> {
				if (!syncing[0]) tabbedPane.putClientProperty("JTabbedPane.tabType", option);
			});
			group.add(jcbmi);
			popup.add(jcbmi);
			styleItems.put(option, jcbmi);
		}
		// Placement
		MenuItems.addSeparator(popup, "Tab Placement:");
		group = new ButtonGroup();
		for (final String pos : new String[]{"Top", "Left", "Bottom", "Right"}) {
			final JCheckBoxMenuItem jcbmi2 = new JCheckBoxMenuItem(pos, "Top".equals(pos));
			jcbmi2.addItemListener(e -> {
				if (syncing[0]) return;
				switch (pos) {
					case "Left":
						tabbedPane.setTabPlacement(JTabbedPane.LEFT);
						tabbedPane.putClientProperty("JTabbedPane.tabWidthMode", "preferred");
						break;
					case "Bottom":
						tabbedPane.putClientProperty("JTabbedPane.tabWidthMode", "compact");
						tabbedPane.setTabPlacement(JTabbedPane.BOTTOM);
						break;
					case "Right":
						tabbedPane.setTabPlacement(JTabbedPane.RIGHT);
						tabbedPane.putClientProperty("JTabbedPane.tabWidthMode", "preferred");
						break;
					default:
						tabbedPane.putClientProperty("JTabbedPane.tabWidthMode", "compact");
						tabbedPane.setTabPlacement(JTabbedPane.TOP);
						break;
				}
			});
			group.add(jcbmi2);
			popup.add(jcbmi2);
			placementItems.put(pos, jcbmi2);
		}
		popup.addPopupMenuListener(new javax.swing.event.PopupMenuListener() {
			@Override
			public void popupMenuWillBecomeVisible(final javax.swing.event.PopupMenuEvent e) {
				final String placement = switch (tabbedPane.getTabPlacement()) {
					case JTabbedPane.LEFT -> "Left";
					case JTabbedPane.BOTTOM -> "Bottom";
					case JTabbedPane.RIGHT -> "Right";
					default -> "Top";
				};
				select(placementItems, placement);
				select(styleItems, "card".equals(tabbedPane.getClientProperty("JTabbedPane.tabType")) ? "card" : "underlined");
				select(layoutItems, Integer.valueOf(SwingConstants.TOP).equals(
						tabbedPane.getClientProperty("JTabbedPane.tabIconPlacement")) ? "Relaxed" : "Compact");
			}
			private void select(final java.util.Map<String, JCheckBoxMenuItem> items, final String key) {
				syncing[0] = true;
				items.forEach((k, item) -> item.setSelected(k.equalsIgnoreCase(key)));
				syncing[0] = false;
			}
			@Override public void popupMenuWillBecomeInvisible(final javax.swing.event.PopupMenuEvent e) {}
			@Override public void popupMenuCanceled(final javax.swing.event.PopupMenuEvent e) {}
		});
		return tabbedPane;
	}

	public static void closeAllPlots() {
		try {
			SNTChart.closeAll();
			final Window[] windows = Window.getWindows();
			for (final Window window : windows) {
				if (window.getName() != null && window.getName().toLowerCase().startsWith("snt")) {
					window.dispose();
				} else if (window instanceof PlotWindow pw && pw.getPlot() instanceof ShollPlot) {
					window.dispose();
				}
			}
		} catch (final Throwable ignored) {
			// Fail silently
		}
	}

	@SuppressWarnings("unchecked")
	private static <T> T findComponent(final Container container, final Class<T> type) {
		for (final Component comp : container.getComponents()) {
			if (type.isInstance(comp)) {
				return (T) comp;
			}
			if (comp instanceof Container) {
				final T found = findComponent((Container) comp, type);
				if (found != null) return found;
			}
		}
		return null;
	}

	public static class Toolbars {

		public static JComponent separator() {
			return new JToolBar.Separator(null);
		}
	}

	public static class Windows {

		public static void applyDimensions(final Window window, final Window reference) {
			if (window instanceof Frame f1 && reference instanceof Frame f2) {
				f1.setExtendedState(f2.getExtendedState());
			}
			window.setLocation(reference.getLocation());
			window.setMinimumSize(reference.getMinimumSize());
			window.setSize(reference.getSize());
			window.setMaximumSize(reference.getMaximumSize());
			window.setPreferredSize(reference.getPreferredSize());
		}

		/**
		 * Centers a window on the union of the bounds of the showing reference components, on the
		 * screen holding the center of that union. Centers on the default screen when no reference
		 * is showing (or none is given)
		 */
		public static void center(final Window target, final Component... references) {
			Rectangle union = null;
			if (references != null) {
				for (final Component c : references) {
					if (c == null || !c.isShowing()) continue;
					final Rectangle r = new Rectangle(c.getLocationOnScreen(), c.getSize());
					union = (union == null) ? r : union.union(r);
				}
			}
			center(target, union);
		}

		/**
		 * Centers a window on the given screen bounds, clamped to the screen holding their center.
		 * Centers on the default screen if {@code bounds} is null
		 */
		public static void center(final Window target, final Rectangle bounds) {
			if (target == null) {
				throw new IllegalArgumentException("target must not be null");
			}
			if (bounds == null) {
				target.setLocationRelativeTo(null);
				return;
			}
			final Rectangle screen = getGraphicsConfigurationAt(bounds.x + bounds.width / 2,
					bounds.y + bounds.height / 2).getBounds();
			final Dimension size = target.getSize();
			final int x = bounds.x + (bounds.width - size.width) / 2;
			final int y = bounds.y + (bounds.height - size.height) / 2;
			target.setLocation(Math.clamp(x, screen.x, screen.x + screen.width - size.width),
					Math.clamp(y, screen.y, screen.y + screen.height - size.height));
		}

		public static Window getActiveWindow() {
			return KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow();
		}

		private static GraphicsConfiguration getGraphicsConfigurationAt(int x, int y) {
			for (GraphicsDevice gd : GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices()) {
				GraphicsConfiguration gc = gd.getDefaultConfiguration();
				if (gc.getBounds().contains(x, y)) {
					return gc;
				}
			}
			// Fallback to default screen
			return GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice().getDefaultConfiguration();
		}

		/**
		 * The screen area actually usable for positioning windows on {@code c}'s screen, i.e., its
		 * {@link GraphicsConfiguration} bounds shrunk by the OS-reported screen insets (taskbar, dock, menu bar)
		 */
		public static Rectangle usableScreenBounds(final Component c) {
			final GraphicsConfiguration gc = c.getGraphicsConfiguration();
			final Rectangle bounds = gc.getBounds();
			final Insets insets = Toolkit.getDefaultToolkit().getScreenInsets(gc);
			return new Rectangle(bounds.x + insets.left, bounds.y + insets.top,
					bounds.width - insets.left - insets.right, bounds.height - insets.top - insets.bottom);
		}

		/**
		 * Positions a target window relative to a reference window while preventing it from
		 * being hidden behind system docks, taskbars, or menu bars across macOS, Windows, and Linux.
		 *
		 * <p><b>Precondition:</b> The target window must have its size initialized
		 *
		 * @param target    the window to be positioned (e.g., JFrame, JDialog); cannot be null
		 * @param reference the reference window to position relative to; if null or not visible,
		 *                  the target window centers on the primary screen launcher bounds
		 */
		public static void setLocationRelativeTo(final Window target, final Window reference) {
			if (target == null) {
				throw new IllegalArgumentException("Target window cannot be null.");
			}

			// 1. Initial baseline positioning relative to the component
			target.setLocationRelativeTo(reference);

			// 2. Resolve the correct monitor: prefer reference's screen if it is showing, else target's own
			final Component gcSource = (reference != null && reference.isShowing()) ? reference : target;

			// 3. Usable area of that screen (taskbar/dock/menu bar excluded)
			final Rectangle usable = usableScreenBounds(gcSource);

			// 4. Clamp the coordinates to stay completely within the safe zone
			final int finalX = Math.clamp(target.getX(), usable.x, usable.x + usable.width - target.getWidth());
			final int finalY = Math.clamp(target.getY(), usable.y, usable.y + usable.height - target.getHeight());

			// 5. Apply safely-clamped bounds back to the target frame
			target.setLocation(finalX, finalY);
		}

		/**
		 * Positions a target window immediately to the right of a reference window, clamped to
		 * stay within the screen's usable bounds (docks/taskbars excluded). Falls back to
		 * {@link #center(Window, Component...)} if the reference is unavailable, or to
		 * {@link #setLocationRelativeTo(Window, Window)} if there is no room to its right
		 * (e.g., the reference sits near the screen's right edge)
		 *
		 * <p><b>Precondition:</b> The target window must have its size initialized
		 *
		 * @param target    the window to be positioned (e.g., JFrame, JDialog); cannot be null
		 * @param reference the window to position beside; if null or not showing, target centers
		 *                  on the primary screen instead
		 */
		public static void setLocationNextTo(final Window target, final Window reference) {
			if (target == null) {
				throw new IllegalArgumentException("target cannot be null");
			}
			if (reference == null || !reference.isShowing()) {
				center(target);
				return;
			}
			final Rectangle usable = usableScreenBounds(reference);
			final Rectangle refBounds = reference.getBounds();
			final int x = refBounds.x + refBounds.width;
			if (x + target.getWidth() > usable.x + usable.width) {
				// no room to the right on this screen: fall back to centering on the reference
				setLocationRelativeTo(target, reference);
				return;
			}
			final int minY = usable.y;
			final int maxY = usable.y + usable.height - target.getHeight();
			target.setLocation(x, Math.clamp(refBounds.y, minY, maxY));
		}

		public static Window getConsole() {
			for (final Window w : JFrame.getWindows()) {
				if (w instanceof JFrame && ("Console".equals(((JFrame) w).getTitle()))) {
					return w;
				}
			}
			return null;
		}

		/** Brings the (scijava) console pane to front */
		public static void showConsole() {
			try {
				final ConsolePane<?> console = SNTUtils.getContext().service(UIService.class).getDefaultUI().getConsolePane();
				if (console != null) console.show();
			} catch (final Exception ignored) {
				// do nothing
			}
		}

		public static void removeIcon(final Object rootPaneContainerOrWindow) {
			if (rootPaneContainerOrWindow instanceof RootPaneContainer)
				((RootPaneContainer) rootPaneContainerOrWindow).getRootPane().putClientProperty(FlatClientProperties.TITLE_BAR_SHOW_ICON, false);
			else if (rootPaneContainerOrWindow instanceof Window)
				((Window)rootPaneContainerOrWindow).setIconImage(new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB_PRE));
		}

		public static void setAutoDismiss(final JDialog dialog) {
			final int DELAY = 3000;
			final Timer timer = new Timer(DELAY, e -> dialog.dispose());
			timer.setRepeats(false);
			dialog.addMouseListener(new MouseAdapter() {

				private long lastUpdate;

				@Override
				public void mouseClicked(final MouseEvent e) {
					dialog.dispose();
				}

				@Override
				public void mouseExited(final MouseEvent e) {
					if (System.currentTimeMillis() - lastUpdate > DELAY) dialog.dispose();
					else timer.start();
				}

				@Override
				public void mouseEntered(final MouseEvent e) {
					lastUpdate = System.currentTimeMillis();
					timer.stop();
				}

			});
			timer.start();
		}

		public static void tile(final List<? extends Window> windowList, final boolean resize) {
			if (windowList == null || windowList.isEmpty()) return;

			final List<? extends Window> windows = List.copyOf(windowList);
			final int n = windows.size();

			// Get screen bounds
			final GraphicsEnvironment ge = GraphicsEnvironment.getLocalGraphicsEnvironment();
			final Rectangle screen = ge.getMaximumWindowBounds();

			// Calculate grid dimensions
			final int cols = (int) Math.ceil(Math.sqrt(n));
			final int rows = (int) Math.ceil((double) n / cols);

			// Calculate tile size with small gap
			final int gap = 2;
			final int tileWidth = (resize)
					? (screen.width - (cols + 1) * gap) / cols
					: windows.stream().mapToInt(w -> w.getSize().width).max().orElse(500);
			final int tileHeight = (resize)
					? (screen.height - (rows + 1) * gap) / rows
					: windows.stream().mapToInt(w -> w.getSize().height).max().orElse(500);

			// Position windows in grid
			for (int i = 0; i < n; i++) {
				final int col = i % cols;
				final int row = i / cols;
				final int x = screen.x + gap + col * (tileWidth + gap);
				final int y = screen.y + gap + row * (tileHeight + gap);

				final Window window = windows.get(i);
				if (resize) {
					window.setBounds(x, y, tileWidth, tileHeight);
				} else {
					window.setLocation(x, y);
				}
				window.toFront();
			}

			SwingUtilities.invokeLater(() -> windows.forEach(w -> w.setVisible(true)));
		}

		public static void addCloseShortcut(final JFrame frame) {
			// Add Ctrl+W (Linux/Windows) or Cmd+W (Mac) to close window
			final int closeModifier = Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx();
			frame.getRootPane().getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
					.put(KeyStroke.getKeyStroke(KeyEvent.VK_W, closeModifier), "closeWindow");
			frame.getRootPane().getActionMap().put("closeWindow", new AbstractAction() {
				@Override
				public void actionPerformed(final ActionEvent e) {
					frame.dispatchEvent(new WindowEvent(frame, WindowEvent.WINDOW_CLOSING));
				}
			});
		}
	}

	/**
	 * Stateful "visiting zoom" helper used by widgets that navigate the canvas with "GoTo"-type of actions
	 * The default zoom is roughly two zoom steps above the current canvas magnification, falling back to
	 * {@value #DEFAULT_PERCENT}% when no image is loaded.
	 */
	public static class VisitingZoom {

		public static final int MIN_PERCENT = 25;
		public static final int MAX_PERCENT = 3200;
		public static final int DEFAULT_PERCENT = 600;
		private static final int STEP = 50;

		private int percentage;

		public VisitingZoom() { this(DEFAULT_PERCENT); }

		public VisitingZoom(final int initialPercentage) {
			this.percentage = clamp(initialPercentage);
		}

		/** @return current zoom level in percent (in {@code [25, 3200]}). */
		public int percentage() { return percentage; }

		/** @return current zoom level as a fraction (e.g. {@code 6.0} for 600%). */
		public double fraction() { return percentage / 100.0; }

		/** Sets the percentage, clamped to the allowed range. */
		public void setPercentage(final int p) { this.percentage = clamp(p); }

		/**
		 * Resets the percentage to roughly two zoom steps above the
		 * image canvas's current magnification, or
		 * {@value #DEFAULT_PERCENT}% when {@code imp == null} or has no
		 * canvas yet.
		 */
		public void resetFor(final ij.ImagePlus imp) {
			try {
				percentage = defaultPercentageFor(imp);
			} catch (final NullPointerException ignored) {
				percentage = DEFAULT_PERCENT;
			}
		}

		/**
		 * Builds a {@link JSpinner} bound to this state. Editing the
		 * spinner updates the percentage; external mutations need to
		 * call {@link JSpinner#setValue(Object) setValue} on the spinner
		 * directly.
		 */
		public JSpinner buildSpinner() {
			final JSpinner s = Fields.integerSpinner(
					percentage, MIN_PERCENT, MAX_PERCENT, STEP, true);
			s.setToolTipText("Zoom level (" + MIN_PERCENT + "–" + MAX_PERCENT
					+ "%) used when navigating to a row");
			s.addChangeListener(e -> setPercentage((int) s.getValue()));
			return s;
		}

		private static int clamp(final int p) {
			return Math.clamp(p, MIN_PERCENT, MAX_PERCENT);
		}

		public int defaultPercentageFor(final ij.ImagePlus imp) {
			if (imp == null)
				return DEFAULT_PERCENT;
			final ij.gui.ImageCanvas canvas = imp.getCanvas();
			if (canvas == null)
				return DEFAULT_PERCENT;
			final double currentMag = canvas.getMagnification();
			final double nextUp1x = ImpUtils.nextZoomLevel(currentMag);
			final double nextUp2x = ImpUtils.nextZoomLevel(nextUp1x);
			return clamp((int) Math.round(nextUp2x * 100));
		}

		void showStatus(final String msg) {
			final sc.fiji.snt.SNT snt = SNTUtils.getInstance();
			if (snt != null && snt.getUI() != null) snt.getUI().showStatus(msg, true);
		}

		ij.ImagePlus getImagePlus() {
			final sc.fiji.snt.SNT snt = SNTUtils.getInstance();
			return (snt == null) ? null : snt.getImagePlus();
		}

		public JMenu zoomControls(final String title, final String description) {
			final JMenu presetsMenu = new JMenu(title);
			presetsMenu.setIcon(IconFactory.menuIcon(GLYPH.MAGNIFIED_LOCATION));
			final ButtonGroup buttonGroup = new ButtonGroup();
			final int currentZl = percentage();
			final Map<Integer, JRadioButtonMenuItem> presets = new TreeMap<>();
			for (final int zl : new int[]{33, 50, 100, 200, 400, 600, 800, 1000}) {
				final JRadioButtonMenuItem item = new JRadioButtonMenuItem(zl + "%");
				item.setSelected(currentZl == zl);
				item.addActionListener(e -> {
					setPercentage(zl);
					showStatus(title + " set to " + zl + "%");
				});
				buttonGroup.add(item);
				presetsMenu.add(item);
				presets.put(zl, item);
			}
			//presetsMenu.addSeparator();
			final JRadioButtonMenuItem chooseOther = new JRadioButtonMenuItem("Other...", !presets.containsKey(currentZl));
			buttonGroup.add(chooseOther);
			presetsMenu.add(chooseOther);
			chooseOther.addActionListener(e -> {
				final String suffixMsg;
				final ij.ImagePlus imp = SNTUtils.getInstance().getImagePlus();
				if (imp != null) {
					suffixMsg = String.format(" (image default: %d%%):", defaultPercentageFor(imp));
				} else {
					suffixMsg = ":";
				}
				final Integer zl = new GuiUtils().getInt(
						"Preferred zoom level (%) when navigating to " + description + suffixMsg,
						title, percentage(), 200, 3200);
				if (zl != null) {
					setPercentage(zl);
					showStatus(title + " set to " + zl + "%");
					if (presets.get(zl) != null) presets.get(zl).setSelected(true);
				}
			});
			presetsMenu.addSeparator();
			final JMenuItem resetZoomItem = new JMenuItem("Reset Zoom Level", IconFactory.menuIcon(GLYPH.UNDO));
			resetZoomItem.setToolTipText(
					"<HTML>Resets level to two <i>Zoom In [+]</i> operations above the current image zoom");
			resetZoomItem.addActionListener(e -> {
				final ij.ImagePlus imp = getImagePlus();
				if (imp == null) {
					showStatus("Current zoom unknown: No image is loaded...");
				} else {
					final int resetZl = defaultPercentageFor(imp);
					setPercentage(resetZl);
					final JRadioButtonMenuItem match = presets.get(resetZl);
					if (match != null) match.setSelected(true);
					else chooseOther.setSelected(true);
					showStatus(title + " reset to " + resetZl + "%");
				}
			});
			presetsMenu.add(resetZoomItem);

			// sync radio state every time the menu is about to open
			presetsMenu.addMenuListener(new javax.swing.event.MenuListener() {
				@Override
				public void menuSelected(javax.swing.event.MenuEvent e) {
					final int now = percentage();
					final JRadioButtonMenuItem match = presets.get(now);
					if (match != null) match.setSelected(true);
					else chooseOther.setSelected(true);
				}

				@Override
				public void menuDeselected(javax.swing.event.MenuEvent e) {
				}

				@Override
				public void menuCanceled(javax.swing.event.MenuEvent e) {
				}
			});
			return presetsMenu;
		}
	}


	/**
	 * Handle to a message painted over a window or one of its components. The overlay is mouse-transparent and
	 * non-modal. It takes over the window's glass pane until {@link #dispose()} is called, which restores the
	 * previous one. Overlays on the same window should be disposed in reverse order of creation. All methods can be
	 * called from any thread.
	 */
	public static final class Overlay {

		private final JRootPane root;
		private final JDialog fallback;
		private final Veil veil;
		private Component previous;
		private boolean previousVisible;

		// No window to paint on: wraps a floating dialog instead
		private Overlay(final JDialog fallback) {
			this.root = null;
			this.veil = null;
			this.fallback = fallback;
		}

		private Overlay(final JRootPane root, final JComponent target, final String msg, final float fontScale) {
			this.root = root;
			this.fallback = null;
			this.veil = new Veil(target, msg, fontScale);
			onEDT(() -> {
				previous = root.getGlassPane();
				previousVisible = previous.isVisible();
				root.setGlassPane(veil);
				veil.setVisible(true);
			});
		}

		/**
		 * Changes the message
		 *
		 * @param msg the new message
		 */
		public void setMessage(final String msg) {
			if (veil != null) onEDT(() -> {
				veil.message = msg;
				veil.repaint();
			});
		}

		/**
		 * Displays a progress bar under the message
		 *
		 * @param fraction the fraction completed, between 0 and 1. A negative value hides the bar
		 */
		public void setProgress(final double fraction) {
			if (veil != null) onEDT(() -> {
				veil.progress = fraction;
				veil.repaint();
			});
		}

		/**
		 * Removes the overlay after a delay, e.g., to leave a final message on display. Hides the progress bar.
		 *
		 * @param delayMillis the delay, in milliseconds
		 */
		public void disposeAfter(final int delayMillis) {
			setProgress(-1);
			onEDT(() -> {
				final Timer timer = new Timer(delayMillis, e -> dispose());
				timer.setRepeats(false);
				timer.start();
			});
		}

		/** Removes the overlay */
		public void dispose() {
			if (fallback != null) {
				fallback.dispose();
				return;
			}
			onEDT(() -> {
				if (root.getGlassPane() == veil) {
					root.setGlassPane(previous);
					previous.setVisible(previousVisible);
				} else {
					veil.setVisible(false);
				}
			});
		}

		private static void onEDT(final Runnable r) {
			if (SwingUtilities.isEventDispatchThread()) r.run();
			else SwingUtilities.invokeLater(r);
		}

		private static final class Veil extends JComponent {
			private final JComponent target;
			private final float fontScale;
			private volatile String message;
			private volatile double progress = -1;

			Veil(final JComponent target, final String message, final float fontScale) {
				this.target = target;
				this.message = message;
				this.fontScale = fontScale;
				setOpaque(false);
			}

			@Override
			public boolean contains(final int x, final int y) {
				return false; // let mouse events through
			}

			@Override
			protected void paintComponent(final Graphics g) {
				final Component t = (target != null) ? target : getRootPane().getContentPane();
				if (!t.isShowing() || t.getWidth() < 1) return;
				// Colors come from the component being veiled, so that text always contrasts with background
				Component src = t;
				if (t instanceof JScrollPane sp && sp.getViewport().getView() != null) src = sp.getViewport().getView();
				final Color bg = src.getBackground();
				Color fg = src.getForeground();
				if (fg == null) fg = UIManager.getColor("Label.foreground");
				final Point p = SwingUtilities.convertPoint(t, 0, 0, this);
				final Rectangle r = new Rectangle(p.x, p.y, t.getWidth(), t.getHeight());
				final Graphics2D g2 = (Graphics2D) g.create();
				g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
				g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
				g2.clipRect(r.x, r.y, r.width, r.height); // text never spills over neighboring components
				g2.setComposite(AlphaComposite.SrcOver.derive(0.4f));
				g2.setColor(bg);
				g2.fillRect(r.x, r.y, r.width, r.height);
				g2.setComposite(AlphaComposite.SrcOver);
				g2.setFont(getFont().deriveFont(Font.BOLD, getFont().getSize2D() * fontScale));
				final FontMetrics fm = g2.getFontMetrics();
				final List<String> lines = wrap(String.valueOf(message), fm, Math.max(50, r.width - 40));
				final int lineH = fm.getHeight();
				final int pad = 12;
				int textW = 0;
				for (final String line : lines) textW = Math.max(textW, fm.stringWidth(line));
				final double prog = progress;
				final int barH = (prog >= 0) ? 6 : 0;
				final int barGap = (prog >= 0) ? 8 : 0;
				final int boxW = Math.max(textW, (prog >= 0) ? Math.min(300, r.width - 40) : 0) + 2 * pad;
				final int boxH = lines.size() * lineH + barGap + barH + 2 * pad;
				final int boxX = r.x + (r.width - boxW) / 2;
				final int boxY = r.y + (r.height - boxH) / 2;
				// Backing plaque, for legibility over content
				g2.setComposite(AlphaComposite.SrcOver.derive(0.85f));
				g2.setColor(bg);
				g2.fillRoundRect(boxX, boxY, boxW, boxH, 12, 12);
				g2.setComposite(AlphaComposite.SrcOver);
				g2.setColor(fg);
				int y = boxY + pad + fm.getAscent();
				for (final String line : lines) {
					g2.drawString(line, r.x + (r.width - fm.stringWidth(line)) / 2, y);
					y += lineH;
				}
				if (prog >= 0) {
					final int barW = boxW - 2 * pad;
					final int barY = boxY + pad + lines.size() * lineH + barGap;
					g2.setComposite(AlphaComposite.SrcOver.derive(0.25f));
					g2.fillRoundRect(boxX + pad, barY, barW, barH, barH, barH);
					g2.setComposite(AlphaComposite.SrcOver);
					g2.fillRoundRect(boxX + pad, barY, (int) Math.round(barW * Math.min(1d, prog)), barH, barH, barH);
				}
				g2.dispose();
			}

			private static List<String> wrap(final String text, final FontMetrics fm, final int maxWidth) {
				final List<String> lines = new ArrayList<>();
				for (final String paragraph : text.split("\n")) {
					final StringBuilder line = new StringBuilder();
					for (String word : paragraph.split(" ")) {
						if (line.length() > 0 && fm.stringWidth(line + " " + word) > maxWidth) {
							lines.add(line.toString());
							line.setLength(0);
						}
						// Break tokens that are wider than the available width (e.g., file paths)
						while (fm.stringWidth(word) > maxWidth && word.length() > 1) {
							int cut = word.length() - 1;
							while (cut > 1 && fm.stringWidth(word.substring(0, cut)) > maxWidth) cut--;
							if (line.length() > 0) {
								lines.add(line.toString());
								line.setLength(0);
							}
							lines.add(word.substring(0, cut));
							word = word.substring(cut);
						}
						if (line.length() > 0) line.append(' ');
						line.append(word);
					}
					lines.add(line.toString());
				}
				return lines;
			}
		}
	}

	/** An undecorated, always-on-top dialog that floats a short message near its parent; used by {@link #floatingMsg}. */
	private class FloatingDialog extends JDialog implements ComponentListener, WindowListener {

		private static final long serialVersionUID = 1L;

		public FloatingDialog(final String msg) {
			super();
			setUndecorated(true);
			setModal(false);
			setResizable(false);
			setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
			setAlwaysOnTop(true);
			final JLabel label = getLabel(msg);
			label.setHorizontalAlignment(SwingConstants.CENTER);
			getRootPane().setBorder(new EmptyBorder(5, 5, 5, 5));
			applyRoundCorners(label);
			add(label);
			pack();
			centerOnParent();
			if (parent != null) parent.addComponentListener(this);
		}

		@Override
		public void dispose() {
			if (parent != null) parent.removeComponentListener(this);
			super.dispose();
		}

		private void centerOnParent() {
			if (parent == null) return;
			final Point p = new Point(parent.getWidth() / 2 - getWidth() / 2, parent
					.getHeight() / 2 - getHeight() / 2);
			setLocation(p.x + parent.getX(), p.y + parent.getY());
		}

		private void recenter() {
			assert SwingUtilities.isEventDispatchThread();
			// setVisible(false);
			centerOnParent();
			// setVisible(true);
		}

		@Override
		public void componentResized(final ComponentEvent e) {
			recenter();
		}

		@Override
		public void componentMoved(final ComponentEvent e) {
			recenter();
		}

		@Override
		public void componentShown(final ComponentEvent e) {
			setVisible(true);
			toFront();
		}

		@Override
		public void componentHidden(final ComponentEvent e) {
			setVisible(false);
		}

		@Override
		public void windowClosing(final WindowEvent e) {
			setVisible(false);
		}

		@Override
		public void windowIconified(final WindowEvent e) {
			setVisible(false);
		}

		@Override
		public void windowDeiconified(final WindowEvent e) {
			setVisible(true);
			toFront();
		}

		@Override
		public void windowOpened(final WindowEvent e) {
			// do nothing
		}

		@Override
		public void windowClosed(final WindowEvent e) {
			setVisible(false);
		}

		@Override
		public void windowActivated(final WindowEvent e) {
			// do nothing
		}

		@Override
		public void windowDeactivated(final WindowEvent e) {
			// do nothing
		}

	}

	/** Utility methods for building and configuring {@link JMenuItem}/{@link JMenu} entries. */
	public static class MenuItems {

		/** Label of the item returned by {@link #connectHelp(Supplier, Runnable, Runnable)} */
		public static final String CONNECT_HELP_LABEL = NodeEditCommand.MENU_INDENT + "Connect To Help...";

		private static final String CONNECT_HELP_HTML = "<HTML><b>Quick Connect</b> (BDV/BVV), in <i>Edit Mode</i>:"
				+ "<ol>"
				//+ "  <li>Select the <b>parent</b> path using <tt>G</tt> (<u>G</u>rab path around cursor)</li>"
				+ "  <li>Hover near the node of the <b>child</b> path to connect from (typically a start or end node)<br>"
				+ "      and press <tt>Shift+C</tt>: The nearest node is picked</li>"
				+ "  <li>Move the cursor to the <b>parent</b> path: Its nearest node is highlighted and previewed<br>"
				+ "      by a dotted line. Paths that cannot be connected to (e.g., the child's own branches)<br>"
				+ "      are dimmed and flagged in red</li>"
				+ "  <li>Click (or press <tt>Enter</tt>) to connect. <tt>Esc</tt> cancels</li>"
				+ "</ol><b>Two-Step Connect</b> (All Tracing Canvas), in <i>Edit Mode</i>:<ol>"
				+ "  <li>Select the <b>parent</b> path using <tt>G</tt> (<u>G</u>rab path around cursor)</li>"
				+ "  <li>Hover over the node where the child should branch from</li>"
				+ "  <li>Press <tt>G</tt> to switch to the <b>child</b> path</li>"
				+ "  <li>Select the child's connection node (typically a start or end node)</li>"
				+ "  <li>Press <tt>C</tt> to <u>C</u>onnect</li>"
				+ "</ol>Notes:<ul>"
				+ "  <li>Quick connect: The path being edited becomes the child without confirmation</li>"
				+ "  <li>Two-step connect: A confirmation dialog shows the parent/child assignment, with<br>"
				+        "options to swap roles</li>"
				+ "  <li>Child paths are automatically re-oriented to maintain proper tree structure</li>"
				+ "  <li>If connection points are distant, a bridging segment is created automatically</li>"
				+ "  <li>If the child's selected node is mid-path, a T-junction is created</li>"
				+ "  <li>Fitted paths are supported: their fits are preserved whenever possible, otherwise<br>"
				+ "      discarded</li>"
				+ "  <li>Loop-forming connections are not allowed</li>"
				+ "  <li>To concatenate or combine paths end-to-end, use Path Manager's Edit menu</li>"
				+ "</ul>";

		/**
		 * Menu item that opens the "how to connect two paths in Edit Mode" help dialog (shared by the
		 * InteractiveTracerCanvas and Bdv/Bvv context menus)
		 *
		 * @param gui     supplies the GuiUtils used to display the dialog (evaluated when the item is activated)
		 * @param onOpen  optional task run right before the dialog is displayed (may be null)
		 * @param onClose optional task run when the dialog is closed (may be null)
		 * @return the menu item
		 */
		public static JMenuItem connectHelp(final Supplier<GuiUtils> gui, final Runnable onOpen,
				final Runnable onClose) {
			final JMenuItem helpItem = new JMenuItem(CONNECT_HELP_LABEL);
			helpItem.addActionListener(e -> {
				if (onOpen != null) onOpen.run();
				final JDialog dialog = gui.get().showHTMLDialog(CONNECT_HELP_HTML, CONNECT_HELP_LABEL, false);
				if (onClose != null) {
					dialog.addWindowListener(new WindowAdapter() {
						@Override
						public void windowClosing(final WindowEvent we) {
							onClose.run();
						}
					});
				}
			});
			return helpItem;
		}

		/**
		 * Menu item that prompts for a transparency percentage. Clicking its icon
		 * resets to fully opaque
		 *
		 * @param what       short description of the target (e.g., "meshes"), used in the
		 *                   prompt and tooltip
		 * @param gui        supplies the GuiUtils used for the prompt (evaluated on use)
		 * @param opacity    supplies the current opacity [0, 1], used to pre-fill the
		 *                   prompt. A null return aborts the action (e.g., invalid selection)
		 * @param setOpacity applies the new opacity [0, 1]
		 * @param status     optional consumer of status messages (may be null)
		 * @return the menu item. Its icon resets to fully opaque
		 */
		public static JMenuItem transparencyItem(final String what, final Supplier<GuiUtils> gui,
		                                         final Supplier<Double> opacity, final DoubleConsumer setOpacity,
		                                         final Consumer<String> status) {
			return transparencyItem(what, gui, opacity, 1d, setOpacity, status);
		}

		/**
		 * As {@link #transparencyItem(String, Supplier, Supplier, DoubleConsumer, Consumer)}, but
		 * clicking the icon resets to the specified default
		 *
		 * @param defaultOpacity the opacity [0, 1] restored by the icon
		 */
		public static JMenuItem transparencyItem(final String what, final Supplier<GuiUtils> gui,
		                                         final Supplier<Double> opacity, final double defaultOpacity,
		                                         final DoubleConsumer setOpacity, final Consumer<String> status) {
			final IconActionableMenuItem jmi = new IconActionableMenuItem("Transparency...",
					IconFactory.menuIcon(IconFactory.GLYPH.ADJUST));
			jmi.setToolTipText("<HTML>Adjust transparency of " + what + ".<br>Click icon to reset to "
					+ Math.round((1d - defaultOpacity) * 100) + "%");
			jmi.addActionListener(e -> {
				final Double current = opacity.get();
				if (current == null) return;
				// prompt is in transparency (0% is opaque) but values are opacity
				final int defaultPct = (int) Math.round((1d - current) * 100);
				final Integer pct = gui.get().getPercentage("Transparency of " + what + " (%):",
						"Transparency", defaultPct);
				if (pct == null) return;
				setOpacity.accept((100 - pct) / 100d);
			});
			jmi.setIconHoverIcon(IconFactory.menuIcon(IconFactory.GLYPH.UNDO));
			jmi.addIconActionListener(e -> {
				setOpacity.accept(defaultOpacity);
				if (status != null) status.accept("Transparency reset");
				reshowPopup(jmi);
			});
			return jmi;
		}

		/** Re-displays the popup menu hosting the specified item (e.g., after an icon click closed it) */
		public static void reshowPopup(final JMenuItem item) {
			if (item.getParent() instanceof JPopupMenu popup && popup.getInvoker() != null) {
				final Component invoker = popup.getInvoker();
				SwingUtilities.invokeLater(() -> popup.show(invoker, invoker.getWidth() / 2, invoker.getHeight() / 2));
			}
		}

		/**
		 * Heading label spanning the full width of its menu. Left at its defaults, the menu's BoxLayout offsets
		 * it from the left edge whenever the menu holds an item with HTML text, because such items report a
		 * different maximum width than plain ones
		 */
		private static JLabel headingLabel(final String header) {
			final JLabel label = GuiUtils.leftAlignedLabel(header, false);
			label.setAlignmentX(Component.CENTER_ALIGNMENT); // same as JMenuItem
			label.setMaximumSize(new Dimension(Integer.MAX_VALUE, label.getPreferredSize().height));
			return label;
		}

		public static void addSeparator(final JPopupMenu menu, final String header) {
			final JLabel label = headingLabel(header);
			if (menu.getComponentCount() > 0) menu.addSeparator();
			menu.add(label);
		}

		public static void addSeparator(final JMenu menu, final String header) {
			final JLabel label = headingLabel(header);
			final int nItems = menu.getMenuComponents().length;
			if (nItems > 1 && !(menu.getMenuComponent(nItems-1) instanceof JPopupMenu.Separator)) menu.addSeparator();
			menu.add(label);
		}

		public static void addSeparator(final JPopupMenu menu, final String header, final String helpUrl) {
			if (menu.getComponentCount() > 0) menu.addSeparator();
			menu.add(getMenuItemSeparator(header, null, helpUrl));
		}

		public static void addSeparator(final JMenu menu, final IconFactory.GLYPH glyph, final String header) {
			if (menu.getMenuComponents().length > 1) menu.addSeparator();
			final JMenuItem sep = new JMenuItem(header);
			sep.putClientProperty("cmdFinder-ignore", true);
			sep.setEnabled(false);
			sep.setIcon(IconFactory.menuIcon(glyph, IconFactory.disabledColor()));
			sep.setDisabledIcon(IconFactory.menuIcon(glyph, IconFactory.disabledColor()));
			menu.add(sep);
		}

		/**
		 * Adds a (disabled) header-like separator that reveals a help icon on the right while hovered. Clicking the icon
		 * opens {@code helpUrl}
		 */
		public static void addSeparator(final JPopupMenu menu, final String header, final String tooltip, final String helpUrl) {
			if (menu.getComponentCount() > 0) menu.addSeparator();
			menu.add(getMenuItemSeparator(header, tooltip, helpUrl));
		}

		/** @see #addSeparator(JPopupMenu, String, String, String) */
		public static void addSeparator(final JMenu menu, final String header, final String helpUrl) {
			if (menu.getMenuComponents().length > 1) menu.addSeparator();
			menu.add(getMenuItemSeparator(header, null, helpUrl));
		}

		private static JComponent getMenuItemSeparator(final String header,
															  final String tooltip, final String helpUrl) {
			final JComponent sep = (helpUrl == null) ? new JMenuItem(header) : new HelpHeadingLabel(header, helpUrl);
			sep.putClientProperty("cmdFinder-ignore", true);
			sep.setEnabled(false);
			if (tooltip != null) sep.setToolTipText(tooltip);
			return sep;
		}

		/**
		 * A disabled heading label (laid out exactly as in {@link #headingLabel(String)}, so its text stays
		 * flush with the menu's left edge) that paints a help icon on its right edge while hovered. Disabled
		 * components still receive mouse events, so no extra machinery is needed
		 */
		private static class HelpHeadingLabel extends JLabel {

			private static final int MARGIN = 6;
			// built on first hover, and rebuilt on LaF changes, so they always match the current theme
			private Icon idle, active;
			private boolean hovered, overIcon;

			HelpHeadingLabel(final String header, final String url) {
				super(header);
				setHorizontalAlignment(SwingConstants.LEFT);
				setAlignmentX(Component.CENTER_ALIGNMENT); // same as headingLabel()
				setMaximumSize(new Dimension(Integer.MAX_VALUE, super.getPreferredSize().height));
				final MouseAdapter ma = new MouseAdapter() {
					@Override
					public void mouseEntered(final MouseEvent e) {
						update(true, e);
					}
					@Override
					public void mouseMoved(final MouseEvent e) {
						update(true, e);
					}
					@Override
					public void mouseDragged(final MouseEvent e) { // button held: no mouseMoved events
						update(true, e);
					}
					@Override
					public void mousePressed(final MouseEvent e) {
						update(true, e);
					}
					@Override
					public void mouseExited(final MouseEvent e) {
						update(false, e);
					}
					@Override
					public void mouseReleased(final MouseEvent e) {
						if (iconRect().contains(e.getPoint())) {
							MenuSelectionManager.defaultManager().clearSelectedPath();
							GuiUtils.openURL(url);
						}
					}
				};
				addMouseListener(ma);
				addMouseMotionListener(ma);
				// No mouseExited is delivered if the menu closes under a stationary pointer
				// (e.g., ESC), so reset the hover state whenever the label is hidden
				addHierarchyListener(e -> {
					if ((e.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0 && !isShowing())
						update(false, null);
				});
			}

			private void ensureIcons() {
				if (idle != null) return;
				idle = IconFactory.menuIcon(GLYPH.QUESTION_CIRCLE, IconFactory.disabledColor());
				active = IconFactory.menuIcon(GLYPH.QUESTION_CIRCLE, IconFactory.defaultColor());
			}

			@Override
			public void updateUI() {
				super.updateUI();
				idle = active = null;
			}

			private Rectangle iconRect() {
				ensureIcons();
				return new Rectangle(getWidth() - idle.getIconWidth() - MARGIN, (getHeight() - idle.getIconHeight()) / 2,
						idle.getIconWidth(), idle.getIconHeight());
			}

			private void update(final boolean in, final MouseEvent e) {
				final boolean over = in && iconRect().contains(e.getPoint());
				if (in == hovered && over == overIcon) return;
				hovered = in;
				overIcon = over;
				// Cursors of lightweight components are not honored inside a popup: set it on
				// the popup and its window, which are what the pointer is actually over
				final Cursor cursor = Cursor.getPredefinedCursor(over ? Cursor.HAND_CURSOR : Cursor.DEFAULT_CURSOR);
				setCursor(cursor);
				if (getParent() != null) getParent().setCursor(cursor);
				final Window w = SwingUtilities.getWindowAncestor(this);
				if (w != null) w.setCursor(cursor);
				repaint();
			}

			@Override
			public Dimension getPreferredSize() {
				final Dimension d = super.getPreferredSize();
				ensureIcons();
				d.width += idle.getIconWidth() + 2 * MARGIN; // room for the icon so it never overlaps the text
				return d;
			}

			@Override
			protected void paintComponent(final Graphics g) {
				super.paintComponent(g);
				if (!hovered) return;
				final Rectangle r = iconRect(); // also builds the icons if needed
				(overIcon ? active : idle).paintIcon(this, g, r.x, r.y);
			}
		}

		private MenuItems() {}

		public static Window getParentWindow(final JMenuItem menuItem) {
			try {
				final JPopupMenu popup = (JPopupMenu) menuItem.getParent();
				return SwingUtilities.getWindowAncestor(popup.getInvoker());
			} catch (Throwable ignored) {
				return null;
			}
		}

		public static MenuElement[] getMenuPath(final JMenuItem item) {
			final ArrayDeque<MenuElement> path = new ArrayDeque<>();
			path.addFirst(item);
			Container c = item.getParent();
			while (c != null) {
				if (c instanceof JPopupMenu popup) {
					path.addFirst(popup);
					final Component invoker = popup.getInvoker();
					if (invoker instanceof JMenu menu) {
						path.addFirst(menu);
						c = menu.getParent(); // up toward JMenuBar or another JPopupMenu
					} else if (invoker instanceof JMenuBar jmb) {
						path.addFirst(jmb);
						break;
					} else {
						// standalone popup (e.g. attached to a JButton, invoker null or
						// not a JMenu/JMenuBar): there is no menu chain to open. Remove the
						// popup we just added -- a single-element path skips setSelectedPath
						// and avoids a NullPointerException in FlatLaf's LinuxPopupMenuCanceler
						// which dereferences popup.getInvoker() unconditionally.
						path.removeFirst();
						break;
					}
				} else if (c instanceof JMenuBar jmb) {
					path.addFirst(jmb);
					break;
				} else {
					c = c.getParent();
				}
			}
			return path.toArray(new MenuElement[0]);
		}

		/**
		 * Opens and arms the {@link JMenu}/{@link JMenuBar} chain leading to {@code jmi}, so it becomes
		 * {@link JMenuItem#isShowing() showing} without the user clicking through it (e.g., to anchor a tour
		 * callout, or to reveal a command-finder search hit). Does nothing (returns {@code false}) if {@code jmi}'s
		 * chain could not be resolved this way.
		 * @return {@code true} if {@code jmi} ended up armed/selected
		 */
		public static boolean revealMenuItem(final JMenuItem jmi) {
			final MenuElement[] path = getMenuPath(jmi);
			if (path.length <= 1 || path[0] instanceof JMenu)
				return false;
			try {
				MenuSelectionManager.defaultManager().setSelectedPath(path);
				jmi.setArmed(true);
				return true;
			} catch (final Throwable ignored) {
				return false;
			}
		}

		public static JMenuItem distribution(final Supplier<SNTTable> tableSupplier) {
			final JMenuItem jmi = new JMenuItem("Frequency Distribution(s)...", IconFactory.menuIcon(GLYPH.CHART));
			jmi.addActionListener(e -> {
				final SNTTable table = tableSupplier.get();
				final GuiUtils gUtils = new GuiUtils(getParentWindow(jmi));
				if (table == null || table.getRowCount() == 0) {
					gUtils.error("Measurements table is empty.");
					return;
				}
				if (table.getRowCount() < 2) {
					gUtils.error("Not enough rows to render a histogram.");
					return;
				}
				final List<String> choices = gUtils.getMultipleChoices("Which Column(s)?",
						table.getColumnHeaders().toArray(new String[0]), null);
				if (choices == null) return;
				if (choices.isEmpty())
					gUtils.error("At least one column must be chosen.");
				else
					SNTChart.getHistogram(table, choices, false).show();
			});
			return jmi;
		}

		public static JMenuItem summarize(final Supplier<SNTTable> tableSupplier, final JTable optionalUnderlyingJTable) {
			final JCheckBoxMenuItem mItem = new JCheckBoxMenuItem("Summarize", IconFactory.menuIcon(GLYPH.LIST));
			mItem.addActionListener(e -> {
				final SNTTable sntTable = tableSupplier.get();
				if (sntTable == null || sntTable.getRowCount() < 2) {
					final GuiUtils gUtils = new GuiUtils(getParentWindow(mItem));
					gUtils.error("At least two rows required for statistical summary.");
					mItem.setSelected(false);
					return;
				}
				if (mItem.isSelected()) {
					if (sntTable.isSummarized()) sntTable.removeSummary();
					sntTable.summarize();
					if (optionalUnderlyingJTable == null)
						sntTable.updateDisplay();
					else
						Tables.scrollToBottom(optionalUnderlyingJTable);
				} else {
					sntTable.removeSummary();
					sntTable.updateDisplay();
				}
			});
			return mItem;
		}

		public static JMenuItem save(final Supplier<SNTTable> tableSupplier, final JTable optionalUnderlyingJTable) {
			final JMenuItem saveItem = new JMenuItem("Save As...", IconFactory.menuIcon(GLYPH.SAVE));
			saveItem.addActionListener(e -> {
				final SNTTable sntTable = tableSupplier.get();
				final String title = sntTable.getTitle();
				final String ttl = (title == null || title.isBlank()) ? "Tabular_Data" : title;
				final File f = new File(SNTPrefs.lastKnownDir(), SNTUtils.stripExtension(ttl) + ".csv");
				final GuiUtils gUtils = new GuiUtils((optionalUnderlyingJTable==null)
						? null : optionalUnderlyingJTable.getParent());
				final File out = gUtils.getSaveFile("Save Table", f, "csv");
				if (out != null) {
					try {
						sntTable.save(out);
					} catch (final IOException ex) {
						gUtils.error("Could not save table.");
					}
				}
			});
			return saveItem;
		}

		private static JMenuItem copy(final JTable table, final boolean includeHeaders) {
			final JMenuItem menuItem = new JMenuItem((includeHeaders) ? "Copy With Headers" : "Copy Without Headers");
			menuItem.setIcon(IconFactory.menuIcon('\uf0c5', includeHeaders));
			menuItem.addActionListener(e -> Tables.copyToClipboard(table, includeHeaders));
			return menuItem;
		}

		public static JMenuItem combineCharts() {
			final JMenuItem jmi = new JMenuItem("Combine Charts Into Montage...", IconFactory.menuIcon(GLYPH.GRID));
			jmi.setToolTipText("Combines isolated SNT charts (plots, histograms, etc.) into a grid layout");
			return jmi;
		}

		public static JMenuItem persistenceAnalysis() {
			final JMenuItem jmi = new JMenuItem("Persistent Homology...", IconFactory.menuIcon(GLYPH.BARCODE));
			jmi.setToolTipText("TMD, TMD variants, and Persistence landscapes");
			return jmi;
		}

		public static JMenuItem brainAreaAnalysis() {
			final JMenuItem jmi = new JMenuItem("Brain Area Frequencies...", IconFactory.menuIcon(GLYPH.BRAIN));
			jmi.setToolTipText("Distribution analysis of projection patterns across brain areas");
			return jmi;
		}

		public static JMenuItem devResourceMain() {
			final JMenuItem jmi = openURL("Scripting Documentation", "https://imagej.net/plugins/snt/scripting");
			jmi.setIcon(IconFactory.menuIcon(GLYPH.CODE));
			return jmi;
		}

		public static JMenuItem devResourceJavaAPI() {
			final JMenuItem jmi = openURL("Java API", "https://javadoc.scijava.org/SNT/");
			jmi.setIcon(IconFactory.menuIcon(GLYPH.CODE2));
			return jmi;
		}

		public static JMenuItem devResourcePythonAPI() {
			final JMenuItem jmi = openURL("Python API (PySNT)", "https://pysnt.readthedocs.io/en/latest/");
			jmi.setIcon(IconFactory.menuIcon(GLYPH.CODE2));
			return jmi;
		}

		public static JMenuItem convexHull() {
			final JMenuItem jmi = new JMenuItem("Convex Hull...", IconFactory.menuIcon(GLYPH.DICE_20));
			jmi.setToolTipText(
					"2D/3D convex hull measurement(s).\nMetrics for estimation of dendritic or pre-synaptic fields");
			return jmi;
		}

		public static JMenuItem createDendrogram() {
			final JMenuItem jmi = new JMenuItem("Create Dendrogram", IconFactory.menuIcon(GLYPH.DIAGRAM));
			jmi.setToolTipText("Display reconstructions in Graph Viewer");
			return jmi;
		}

		public static JMenuItem createAnnotationGraph() {
			final JMenuItem jmi = new JMenuItem("Annotation Graph...", IconFactory.menuIcon(GLYPH.BRAIN));
			jmi.setToolTipText("Flow Plots and Ferris-Wheel diagrams from annotated trees");
			return jmi;
		}

		public static JMenuItem measureOptions() {
			final JMenuItem jmi = new JMenuItem("Measure...", IconFactory.menuIcon(GLYPH.TABLE));
			jmi.setToolTipText("Compute detailed metrics & statistics from single cells");
			return jmi;
		}

		public static JMenuItem measureQuick() {
			final JMenuItem jmi = new JMenuItem("Quick Measurements", IconFactory.menuIcon(GLYPH.ROCKET));
			jmi.setToolTipText("Run simplified \"Measure...\" calls using commonly used metrics");
			return jmi;
		}

		public static JMenuItem renderQuick() {
			final JMenuItem jmi = new JMenuItem("Create Figure...", IconFactory.menuIcon(IconFactory.GLYPH.PERSON_CHALKBOARD));
			jmi.setToolTipText("Creates multi-panel figures and illustrations of selected reconstructions");
			return jmi;
		}

		public static JCheckBoxMenuItem debugMode() {
			final JCheckBoxMenuItem jcmi = new JCheckBoxMenuItem("Debug mode", SNTUtils.isDebugMode());
			IconFactory.assignIcon(jcmi, IconFactory.GLYPH.STETHOSCOPE);
			return jcmi;
		}

		public static JMenuItem rootAngleAnalysis() {
			final JMenuItem jmi = new JMenuItem("Root Angle Analysis...", IconFactory.menuIcon(GLYPH.ANGLE_DOWN));
			jmi.setToolTipText("Root angle, mean direction, and centripetal bias analyses");
			return jmi;
		}

		public static JMenuItem saveTablesAndPlots(final GLYPH glyph) {
			final JMenuItem jmi = new JMenuItem("Save Tables & Analysis Plots...", IconFactory.menuIcon(glyph));
			jmi.setToolTipText("Save all tables, plots, and charts currently open");
			return jmi;
		}

		public static JMenuItem shollAnalysis() {
			final JMenuItem jmi = new JMenuItem("Sholl Analysis...", IconFactory.menuIcon(GLYPH.BULLSEYE));
			jmi.setToolTipText("Sholl analysis using pre-defined focal points");
			return jmi;
		}

		public static JMenuItem strahlerAnalysis() {
			final JMenuItem jmi = new JMenuItem("Strahler Analysis...", IconFactory.menuIcon(GLYPH.BRANCH_CODE));
			jmi.setToolTipText("Horton–Strahler measures of branching complexity");
			return jmi;
		}

		public static JMenuItem fromOpenImage() {
			return new JMenuItem("From Open Image...", IconFactory.menuIcon(GLYPH.IMAGE));
		}

		public static JMenuItem fromFileImage() {
			return new JMenuItem("From File...", IconFactory.menuIcon(GLYPH.FILE_IMAGE));
		}

		public static int defaultHeight() {
			Font font = UIManager.getDefaults().getFont("CheckBoxMenuItem.font");
			if (font == null) font = new Font(Font.SANS_SERIF, Font.PLAIN, 12);
			return (int) Math.ceil(font.getLineMetrics("M", Text.RENDER_CONTEXT).getHeight());
		}

		public static void contrastOptions(final JComponent menuOrPopupMenu, final JComponent component, final boolean includeSeparator) {
			if (includeSeparator)
				menuOrPopupMenu.add(GuiUtils.leftAlignedLabel(" Contrast Options:", false));
			final ButtonGroup bGroup = new ButtonGroup();
			final List<String> options = List.of("None", "Lighter", "Darker");
			options.forEach( option -> {
				final JRadioButtonMenuItem rbmi = new JRadioButtonMenuItem(option, "None".equals(option));
				bGroup.add(rbmi);
				menuOrPopupMenu.add(rbmi);
				rbmi.addActionListener(e -> {
					switch (option) {
						case "Lighter":
							component.putClientProperty(FlatClientProperties.STYLE, "background: lighten($Panel.background,5%)");
							break;
						case "Darker":
							component.putClientProperty(FlatClientProperties.STYLE, "background: darken($Panel.background,5%)");
							break;
						default:
							component.putClientProperty(FlatClientProperties.STYLE, null);
							break;
					}
				});
			});
		}

		public static JMenuItem itemWithoutAccelerator(final String text) {
			class JMenuItemAcc extends JMenuItem {
				// https://stackoverflow.com/a/1719250
				private static final long serialVersionUID = 1L;

				public JMenuItemAcc(final String text) {
					super(text);
				}

				@Override
				public void setAccelerator(final KeyStroke keyStroke) {
					super.setAccelerator(keyStroke);
					getInputMap(WHEN_IN_FOCUSED_WINDOW).put(keyStroke, "none");
				}
			}
			return new JMenuItemAcc(text);
		}

		public static JCheckBoxMenuItem checkboxWithoutAccelerator(final String text, final boolean selected) {
			class JCheckBoxMenuItemAcc extends JCheckBoxMenuItem {
				private static final long serialVersionUID = 1L;

				public JCheckBoxMenuItemAcc(final String text, final boolean selected) {
					super(text, selected);
				}

				@Override
				public void setAccelerator(final KeyStroke keyStroke) {
					super.setAccelerator(keyStroke);
					getInputMap(WHEN_IN_FOCUSED_WINDOW).put(keyStroke, "none");
				}
			}
			return new JCheckBoxMenuItemAcc(text, selected);
		}

		/**
		 * Creates a menu item with a right-aligned shortcut hint, an optional icon,
		 * and no global accelerator binding. Suitable for context/popup menus where
		 * the shortcut is handled elsewhere.
		 *
		 * @param label    the menu item text
		 * @param lstnr    the action listener
		 * @param keystroke the shortcut to display (or {@code null} for none)
		 * @param glyph    the icon glyph (or {@code null} for no icon)
		 * @return the configured menu item
		 */
		public static JMenuItem menuItem(final String label, final ActionListener lstnr,
				final KeyStroke keystroke, final IconFactory.GLYPH glyph) {
			final JMenuItem mi = itemWithoutAccelerator(label);
			mi.addActionListener(lstnr);
			if (keystroke != null) {
				mi.setAccelerator(keystroke);
				mi.setMnemonic(keystroke.getKeyCode());
			}
			if (glyph != null) IconFactory.assignIcon(mi, glyph);
			return mi;
		}

		/**
		 * Creates a menu item with a right-aligned shortcut hint, an optional icon
		 * specified by a font symbol, and no global accelerator binding.
		 *
		 * @param label     the menu item text
		 * @param lstnr     the action listener
		 * @param keystroke  the shortcut to display (or {@code null} for none)
		 * @param symbol    the icon font character (or {@code ' '} for no icon)
		 * @param solid     whether to use the solid font variant
		 * @param color     the icon color
		 * @return the configured menu item
		 */
		public static JMenuItem menuItem(final String label, final ActionListener lstnr,
				final KeyStroke keystroke, final char symbol, final boolean solid, final Color color) {
			final JMenuItem mi = itemWithoutAccelerator(label);
			mi.addActionListener(lstnr);
			if (keystroke != null) {
				mi.setAccelerator(keystroke);
				mi.setMnemonic(keystroke.getKeyCode());
			}
			if (symbol != ' ') IconFactory.assignIcon(mi, symbol, solid, color);
			return mi;
		}

		/**
		 * Creates a checkbox menu item with a right-aligned shortcut hint and no
		 * global accelerator binding.
		 *
		 * @param label     the menu item text
		 * @param selected  the initial selection state
		 * @param lstnr     the action listener
		 * @param keystroke  the shortcut to display (or {@code null} for none)
		 * @return the configured checkbox menu item
		 */
		public static JCheckBoxMenuItem checkboxMenuItem(final String label, final boolean selected,
				final ActionListener lstnr, final KeyStroke keystroke) {
			final JCheckBoxMenuItem mi = checkboxWithoutAccelerator(label, selected);
			mi.addActionListener(lstnr);
			if (keystroke != null) {
				mi.setAccelerator(keystroke);
				mi.setMnemonic(keystroke.getKeyCode());
			}
			return mi;
		}

		public static JMenu helpMenu(final SNTCommandFinder cmdFinder) {
			final JMenu helpMenu = new JMenu("Help");
			if (cmdFinder != null) {
				final JMenuItem mi = (JMenuItem) cmdFinder.getMenuItem(false);
				helpMenu.add(mi);
				helpMenu.addSeparator();
			}
			addSeparator(helpMenu, "Troubleshoot:");
			final JMenuItem doctor = new JMenuItem("Run SNT Doctor...");
			doctor.setIcon(IconFactory.menuIcon(GLYPH.STETHOSCOPE));
			doctor.setToolTipText(DOCTOR_TOOLTIP);
			doctor.putClientProperty("cmdFinder-keywords",
					"problem,diagnostics,crash,system check,capabilities,GPU,OpenGL,slow,repair,reset,cache,RAM");
			doctor.addActionListener(e -> showDoctorDialog(null));
			helpMenu.add(doctor);
			helpMenu.add(openURL("FAQs", DOC_URL + "faq", GLYPH.QUESTION_CIRCLE));
			helpMenu.add(openURL("Known Issues", "https://github.com/morphonets/SNT/issues", GLYPH.BUG));
			helpMenu.add(openURL("Ask a Question", FORUM_URL, GLYPH.COMMENTS));

			addSeparator(helpMenu, "Learn:");
			helpMenu.add(openURL("Main Documentation Page", DOC_URL, GLYPH.HOME));
			helpMenu.add(openURL("User Manual", DOC_URL + "manual", GLYPH.BOOK_READER));
			helpMenu.add(openURL("Analysis", DOC_URL + "analysis", GLYPH.CHART));
			helpMenu.add(openURL("Auto-tracing", DOC_URL + "auto-tracing", GLYPH.ROBOT));
			helpMenu.add(openURL("Big Data", DOC_URL + "big-data", GLYPH.DATABASE));
			helpMenu.add(openURL("Reconstruction Viewer", DOC_URL + "reconstruction-viewer", GLYPH.CUBE));
			helpMenu.add(openURL("Complementary Tools", DOC_URL + "comp-tools", GLYPH.COGS));
			helpMenu.add(openURL("List of Shortcuts", DOC_URL + "key-shortcuts", GLYPH.KEYBOARD));
			helpMenu.add(openURL("Screencasts", DOC_URL + "screencasts", GLYPH.VIDEO));
			helpMenu.add(openURL("Walkthroughs", DOC_URL + "walkthroughs", GLYPH.FOOTPRINTS));

			addSeparator(helpMenu, "Develop:");
			helpMenu.add(devResourceJavaAPI());
			helpMenu.add(devResourcePythonAPI());
			helpMenu.add(devResourceMain());

			addSeparator(helpMenu, "Explore:");
			helpMenu.add(openURL("Computational Neuroanatomy", "https://morphonets.org/computational-neuroanatomy/", GLYPH.GRADUATION_CAP));
			helpMenu.add(openURL("Implemented Algorithms", "https://github.com/morphonets/SNT/blob/master/NOTES.md#algorithms", GLYPH.MATH));
			helpMenu.add(openURL("Release Notes", releaseNotesURL(), GLYPH.NEWSPAPER));
			helpMenu.add(openURL("SNT Manuscripts", CITE_URL, GLYPH.SCROLL));

			helpMenu.addSeparator();
			final JMenuItem about = new JMenuItem("About SNT...");
			about.setIcon(IconFactory.menuIcon(GLYPH.INFO));
			about.addActionListener(e -> showAboutDialog());
			helpMenu.add(about);

			return helpMenu;
		}

		public static JMenuItem openURL(final String label, final String URL, final GLYPH glyph) {
			final JMenuItem mi = openURL(label, URL);
			mi.setIcon(IconFactory.menuIcon(glyph));
			return mi;
		}

		public static JMenuItem openURL(final String label, final String URL) {
			final JMenuItem mi = new JMenuItem(label);
			mi.addActionListener(e -> {
				try {
					// see comment on keyboardCheatSheetButton() on sandboxed browsers
					ij.plugin.BrowserLauncher.openURL(URL);
				} catch (final IOException | UnsupportedOperationException ex) {
					errorPrompt("<HTML>Could not open<br>" + URL);
				}
			});
			return mi;
		}

		public static JMenuItem openHelpURL(final String label, final String URL) {
			final JMenuItem mi = openURL(label, URL);
			mi.setIcon(IconFactory.menuIcon(GLYPH.QUESTION_CIRCLE));
			return mi;
		}

		public static JMenuItem showHelpOnCountingSpines(final boolean streamMode, final Action postDialogAction) {
			final JMenuItem mi = new JMenuItem("Spine/Varicosity Analysis Help", IconFactory.menuIcon(GLYPH.QUESTION_CIRCLE));
			mi.addActionListener(e -> {
				if (postDialogAction == null) {
					GuiUtils.showHTMLDialog(spineHelpMsg(streamMode), "Annotating Spines/Varicosities");
				} else {
					String actionName = (String) postDialogAction.getValue(Action.NAME);
					if (actionName == null) actionName = "Proceed";
					if (new GuiUtils().yesNoHTMLDialog(spineHelpMsg(streamMode), "Annotating Spines/Varicosities",
							actionName, "Dismiss")) {
						final ActionEvent event = new ActionEvent(GuiUtils.class, ActionEvent.ACTION_PERFORMED, actionName);
						postDialogAction.actionPerformed(event);
					}
				}
			});
			return mi;
		}

		private static String spineHelpMsg(final boolean streamMode) {
			return (streamMode)
					? "<HTML><div WIDTH=550>" //
					+ "<b>Option 1: Automated Detection</b>" //
					+ "<ol>" //
					+ "  <li>Run <i>Detect Maxima Around Paths...</i></li>" //
					+ "</ol>" //
					+ "<b>Option 2: Manual Annotation</b>" //
					+ "<ol>" //
					+ "  <li>Click/hover the spine/varicosity and press 'M' in BVV/BDV</li>" //
					+ "  <li>" //
					+ "     After counting, select the path(s) of interest (or none to include all), then run <i>" //
					+ "     Analyze → Spines/Varicosities → Compute Densities from Annotations...</i><br>" //
					+ "  </li>" //
					+ "</ol>" //
					+ "<b>See the <a href=\"https://imagej.net/plugins/snt/spines-varicosities\">User Manual</a> for further details.</b>" //
					+ "</div></HTML>"
					: "<HTML><div WIDTH=550>" //
					+ "<b>Option 1: Automated Detection</b>" //
					+ "<ol>" //
					+ "  <li>Run <i>Detect Maxima Around Paths...</i></li>" //
					+ "</ol>" //
					+ "<b>Option 2: Manual Annotation Using Bookmarks</b>" //
					+ "<ol>" //
					+ "    <li>Hover above the spine/varicosity and press Shift+B to bookmark its location</li>" //
					+ "    <li>" //
					+ "         Once done, select the path(s) of interest (or none to include all), then run <i>" //
					+ "         Analyze → Spines/Varicosities → Compute Densities from Annotations...</i><br>" //
					+ "      </li>" //
					+ "</ol>" //
					+ "<b>Option 3: Manual Annotation Using ROIs</b>" //
					+ "<ol>" //
					+ "  <li>Pause SNT</li>" //
					+ "  <li>Select the multipoint tool in the ImageJ toolbar</li>" //
					+ "  <li>Click on features to count. In 3D images, ensure you are on the correct Z-plane before clicking</li>" //
					+ "  <li>" //
					+ "     After counting, select the path(s) of interest (or none to include all), then run <i>" //
					+ "     Analyze → Spines/Varicosities → Compute Densities from Annotations...</i><br>" //
					+ "     NB: Consider storing clicked locations in the ROI Manager" //
					+ "  </li>" //
					+ "</ol>" //
					+ "<b>Tips on Multipoint Tool Usage</b>:" //
					+ "<ul>" //
					+ "<li>Click and drag a point to move it</li>" //
					+ "<li>Alt+click, or " + GuiUtils.ctrlKey() + "+click on a point to delete it</li>" //
					+ "<li>To delete multiple points, hold Alt and create an area ROI over them</li>" //
					+ "<li><i>Edit → Selection → Select None</i> (" + GuiUtils.ctrlKey() + "+Shift+A) to clear a multipoint selection</li>" //
					+ "<li><i>Edit → Selection → Restore Selection</i> (" + GuiUtils.ctrlKey() + "+Shift+E) to undo deletion</li>" //
					+ "<li>Double-click the Multipoint tool in the main ImageJ toolbar for more options</li>" //
					+ "</ul>" //
					+ "<b>See the <a href=\"https://imagej.net/plugins/snt/spines-varicosities\">User Manual</a> for further details.</b>" //
					+ "</div></HTML>";
		}

		public static LinkedHashMap<String, Color> colorTagPresets() {
			final LinkedHashMap<String, Color> tags = new LinkedHashMap<>();
			tags.put("Red",    new Color(255, 101, 101));
			tags.put("Orange", new Color(255, 164, 91));
			tags.put("Yellow", new Color(255, 214, 84));
			tags.put("Green",  new Color(104, 210, 124));
			tags.put("Blue",   new Color(77,  160, 255));
			tags.put("Purple", new Color(215, 93,  231));
			tags.put("Gray",   new Color(165, 165, 169));
			return tags;
		}

		public static JMenu colorTagMenu(final Component parent, final Consumer<Color> onColorChosen) {
			return (JMenu) colorTagMenu(false, parent, onColorChosen);
		}

		public static JPopupMenu colorTagPopup(final Component parent, final Consumer<Color> onColorChosen) {
			return (JPopupMenu) colorTagMenu(true, parent, onColorChosen);
		}

		public static JComponent colorTagMenu(final boolean asPopup, final Component parent, final Consumer<Color> onColorChosen) {
			final JComponent popup = (asPopup) ? new JPopupMenu() : new JMenu();

			colorTagPresets().forEach((label, color) -> {
				final JMenuItem item = new JMenuItem(label, IconFactory.nodeIcon(color));
				item.addActionListener(e -> onColorChosen.accept(color));
				popup.add(item);
			});
			final JMenuItem customItem = new JMenuItem("Other...", IconFactory.menuIcon(IconFactory.GLYPH.EYE_DROPPER));
			customItem.addActionListener(e -> {
				final Color[] result = {null};
				final JColorChooser chooser = Colors.colorChooser(Color.GRAY);
				final JDialog d = JColorChooser.createDialog(
						(parent == null) ? null : SwingUtilities.getWindowAncestor(parent), "Choose Tag Color",
						true, chooser,
						ev -> result[0] = chooser.getColor(), // OK: color assigned
						null);                                  // Cancel: result stays null
				d.setVisible(true);
				d.toFront();
				if (result[0] != null)  // only fire if user actually confirmed
					onColorChosen.accept(result[0]);
			});
			popup.add(customItem);
			if (asPopup)
				((JPopupMenu)popup).addSeparator();
			else
				((JMenu)popup).addSeparator();
			final JMenuItem removeItem = new JMenuItem("Remove Tag", IconFactory.menuIcon(IconFactory.GLYPH.TRASH));
			removeItem.addActionListener(e -> onColorChosen.accept(null));
			popup.add(removeItem);
			return popup;
		}

		private static String releaseNotesURL() {
			return "https://github.com/morphonets/SNT/releases";
		}
	}

	/**
	 * Utility methods for {@link JTable} configuration and creation.
	 */
	public static class Tables {

		private Tables() {}

		/**
		 * Wraps a JTable in a JScrollPane with sensible defaults: auto-resize
		 * mode set to ALL_COLUMNS, row sorter enabled, and grid lines hidden.
		 *
		 * @param table the table to wrap
		 * @return a configured JScrollPane containing the table
		 */
		public static JScrollPane scrollPane(final JTable table) {
			return scrollPane(table, JTable.AUTO_RESIZE_ALL_COLUMNS, false, false);
		}

		/**
		 * Wraps a JTable in a JScrollPane, applying common configuration.
		 * Auto-row-sorter is enabled, the table fills the viewport, and intercell
		 * spacing is set to zero.
		 *
		 * @param table              the table to wrap
		 * @param autoResizeMode     one of the {@code JTable.AUTO_RESIZE_*} constants
		 * @param showGrid           whether to show grid lines
		 * @param showHorizontalLines whether to show horizontal lines
		 * @return a configured JScrollPane containing the table
		 */
		public static JScrollPane scrollPane(final JTable table, final int autoResizeMode,
		                                     final boolean showGrid, final boolean showHorizontalLines) {
			table.setAutoResizeMode(autoResizeMode);
			table.setAutoCreateRowSorter(true);
			table.setShowGrid(showGrid);
			table.setShowHorizontalLines(showHorizontalLines);
			table.setIntercellSpacing(new java.awt.Dimension(0, 0));
			table.setFillsViewportHeight(true);
			return new JScrollPane(table);
		}

		/**
		 * Creates a header renderer that displays a centered icon instead of
		 * text. Inherits the default header foreground, background, font, and
		 * border so that the column blends with the rest of the table header.
		 *
		 * @param icon    the icon to display
		 * @param tooltip the tooltip for the header cell (may be {@code null})
		 * @return a configured {@link javax.swing.table.TableCellRenderer}
		 */
		public static javax.swing.table.TableCellRenderer iconHeaderRenderer(final Icon icon, final String tooltip) {
			return new javax.swing.table.DefaultTableCellRenderer() {
				{
					setHorizontalAlignment(SwingConstants.CENTER);
					setIcon(icon);
					if (tooltip != null) setToolTipText(tooltip);
				}

				@Override
				public Component getTableCellRendererComponent(final JTable table, final Object value,
				                                               final boolean isSelected, final boolean hasFocus,
				                                               final int row, final int column) {
					if (table != null) {
						final javax.swing.table.JTableHeader header = table.getTableHeader();
						if (header != null) {
							setForeground(header.getForeground());
							setBackground(header.getBackground());
							setFont(header.getFont());
						}
					}
					setText("");
					setBorder(UIManager.getBorder("TableHeader.cellBorder"));
					return this;
				}
			};
		}

		/**
		 * Cell renderer drawing a translucent bar behind right-aligned text, proportional to a value in [0, 1]. The bar
		 * color is interpolated between two colors. Subclasses customize text and tooltips.
		 */
		public static class BarCellRenderer extends javax.swing.table.DefaultTableCellRenderer {

			private final Color low;
			private final Color high;
			// Cached by getTableCellRendererComponent() for paintComponent()
			private double barValue = Double.NaN;
			private boolean rowSelected = false;

			/**
			 * @param low  the bar color for a value of 0
			 * @param high the bar color for a value of 1
			 */
			public BarCellRenderer(final Color low, final Color high) {
				this.low = low;
				this.high = high;
			}

			/**
			 * @param value the value (clamped to [0, 1])
			 * @return the cell text for a valid value
			 */
			protected String formatValue(final double value) {
				final double pct = value * 100;
				// Keep the NaN text reserved for 'not computed': a tiny value is different from an absent one
				return (pct > 0 && pct < 0.5) ? "<1% " : String.format("%.0f%% ", pct);
			}

			/**
			 * @return the cell text for a NaN or non-numeric value
			 */
			protected String missingText() {
				return "n/a ";
			}

			/**
			 * @param table the table
			 * @param row   the view row
			 * @param value the clamped value, or NaN if missing
			 * @return the cell tooltip (may be null)
			 */
			protected String tooltipFor(final JTable table, final int row, final double value) {
				return null;
			}

			@Override
			public Component getTableCellRendererComponent(final JTable table, final Object value,
			                                               final boolean isSelected, final boolean hasFocus,
			                                               final int row, final int column) {
				super.getTableCellRendererComponent(table, "", isSelected, hasFocus, row, column);
				setHorizontalAlignment(SwingConstants.RIGHT);
				rowSelected = isSelected;
				if (value instanceof Double d && !Double.isNaN(d)) {
					barValue = Math.clamp(d, 0, 1);
					setText(formatValue(barValue));
				} else {
					barValue = Double.NaN;
					setText(missingText());
				}
				setToolTipText(tooltipFor(table, row, barValue));
				return this;
			}

			@Override
			protected void paintComponent(final Graphics g) {
				if (!Double.isNaN(barValue) && barValue > 0) {
					final int barW = (int) Math.round(getWidth() * barValue);
					final int r = (int) (low.getRed() + (high.getRed() - low.getRed()) * barValue);
					final int gC = (int) (low.getGreen() + (high.getGreen() - low.getGreen()) * barValue);
					final int b = (int) (low.getBlue() + (high.getBlue() - low.getBlue()) * barValue);
					// Translucent so text remains legible and the selection color still reads as selection
					g.setColor(new Color(r, gC, b, rowSelected ? 40 : 70));
					g.fillRect(0, 0, barW, getHeight());
				}
				super.paintComponent(g);
			}
		}

		/**
		 * Cell renderer for tables comparing alternatives across metrics: right-aligned text in which the cells flagged
		 * as 'best' are drawn in bold over a translucent highlight.
		 */
		public static class BestCellRenderer extends javax.swing.table.DefaultTableCellRenderer {

			private static final Color HIGHLIGHT = new Color(76, 175, 80, 80);
			private final java.util.function.BiPredicate<Integer, Integer> best;
			private boolean highlighted = false;

			/**
			 * @param best tests a (model row, model column) pair, returning true if the cell holds the best value
			 */
			public BestCellRenderer(final java.util.function.BiPredicate<Integer, Integer> best) {
				this.best = best;
			}

			@Override
			public Component getTableCellRendererComponent(final JTable table, final Object value,
			                                               final boolean isSelected, final boolean hasFocus,
			                                               final int row, final int column) {
				super.getTableCellRendererComponent(table, value, isSelected, false, row, column);
				setHorizontalAlignment(SwingConstants.RIGHT);
				highlighted = best.test(table.convertRowIndexToModel(row), table.convertColumnIndexToModel(column));
				final Font f = table.getFont();
				setFont(highlighted ? f.deriveFont(Font.BOLD) : f);
				return this;
			}

			@Override
			protected void paintComponent(final Graphics g) {
				if (highlighted) {
					g.setColor(HIGHLIGHT);
					g.fillRect(0, 0, getWidth(), getHeight());
				}
				super.paintComponent(g);
			}
		}

		/**
		 * Configures a Boolean column to render and edit as a checkbox, with
		 * an optional header tooltip.
		 *
		 * @param table       the table
		 * @param columnIndex the column index
		 * @param tooltip     tooltip for the column header (null to skip)
		 */
		public static void configureCheckboxColumn(final JTable table, final int columnIndex, final String tooltip) {
			final javax.swing.table.TableColumn col = table.getColumnModel().getColumn(columnIndex);
			col.setMaxWidth(40);
			col.setMinWidth(30);
			col.setResizable(false);
			if (tooltip != null) {
				col.setHeaderRenderer(new javax.swing.table.DefaultTableCellRenderer() {
					@Override
					public Component getTableCellRendererComponent(final JTable t, final Object value,
					                                               final boolean isSelected, final boolean hasFocus, final int row, final int column) {
						final Component c = super.getTableCellRendererComponent(t, value, isSelected, hasFocus, row, column);
						if (c instanceof JComponent jc) jc.setToolTipText(tooltip);
						return c;
					}
				});
			}
		}

		/** Client property of tables on which {@link #installAlternatingRows(JTable)} was called */
		public static final String ALTERNATING_ROWS_PROPERTY = "snt.alternatingRows";
		private static final double ALTERNATING_TINT_WEIGHT = 0.06; // small values (0.05-0.08) work best

		/**
		 * For renderers assigned directly to a column (which {@link #installAlternatingRows(JTable)} cannot wrap):
		 * gives the cell the background it would have had, but only if the table is striped. Does nothing otherwise
		 *
		 * @param cell       the component returned by the renderer
		 * @param table      the table
		 * @param isSelected whether the cell is selected (selected cells are not changed)
		 * @param row        the view row of the cell
		 */
		public static void applyAlternatingRowColor(final Component cell, final JTable table,
				final boolean isSelected, final int row) {
			if (isSelected || !Boolean.TRUE.equals(table.getClientProperty(ALTERNATING_ROWS_PROPERTY))) return;
			final Color bg = table.getBackground();
			cell.setBackground((row % 2 == 0) ? bg : SNTColor.mix(bg, table.getForeground(), ALTERNATING_TINT_WEIGHT));
		}

		/**
		 * Applies a subtle alternating-row background tint to a table (zebra striping), without requiring a custom
		 * {@code JTable} subclass. Wraps the default renderer registered for each of the table's column classes so
		 * that unselected rows alternate between the table's own background and a slight tint towards its foreground
		 * color.
		 * <p>
		 * Only affects columns that rely on the class-based default renderer (the normal case). A column with a renderer
		 * assigned directly via {@link javax.swing.table.TableColumn#setCellRenderer(javax.swing.table.TableCellRenderer)}
		 * bypasses the class-based lookup and is left untouched by this method.
		 *
		 * @param table the table to stripe
		 */
		public static void installAlternatingRows(final JTable table) {
			table.putClientProperty(ALTERNATING_ROWS_PROPERTY, Boolean.TRUE);
			final double tintWeight = ALTERNATING_TINT_WEIGHT;
			final Set<Class<?>> columnClasses = new LinkedHashSet<>();
			for (int i = 0; i < table.getColumnCount(); i++) {
				columnClasses.add(table.getColumnClass(i));
			}
			// Tint color only depends on the table's current bg/fg, which rarely change between repaints. Stash it here
			// instead of re-mixing on every cell of every repaint
			final Color[] tintCache = new Color[3]; // [lastBg, lastFg, mixedTint]
			for (final Class<?> columnClass : columnClasses) {
				final javax.swing.table.TableCellRenderer original = table.getDefaultRenderer(columnClass);
				if (original == null) continue;
				table.setDefaultRenderer(columnClass, (tbl, value, isSelected, hasFocus, row, column) -> {
					final Component c = original.getTableCellRendererComponent(tbl, value, isSelected, hasFocus, row, column);
					if (!isSelected) {
						final Color bg = tbl.getBackground();
						final Color fg = tbl.getForeground();
						if (row % 2 == 0) {
							c.setBackground(bg);
						} else {
							if (!bg.equals(tintCache[0]) || !fg.equals(tintCache[1])) {
								tintCache[0] = bg;
								tintCache[1] = fg;
								tintCache[2] = SNTColor.mix(bg, fg, tintWeight);
							}
							c.setBackground(tintCache[2]);
						}
					}
					return c;
				});
			}
		}

		/**
		 * Auto-sizes the preferred width of the given column to fit its content,
		 * with padding.
		 *
		 * @param table       the table
		 * @param columnIndex the column index
		 * @param padding     extra pixels of padding per side
		 */
		public static void autoSizeColumn(final JTable table, final int columnIndex, final int padding) {
			final javax.swing.table.TableColumn col = table.getColumnModel().getColumn(columnIndex);
			int maxWidth = 0;
			for (int row = 0; row < table.getRowCount(); row++) {
				final javax.swing.table.TableCellRenderer renderer = table.getCellRenderer(row, columnIndex);
				final Component comp = table.prepareRenderer(renderer, row, columnIndex);
				maxWidth = Math.max(comp.getPreferredSize().width, maxWidth);
			}
			// Also consider the header, using the table's default header renderer if the column has none of its own
			javax.swing.table.TableCellRenderer headerRenderer = col.getHeaderRenderer();
			if (headerRenderer == null && table.getTableHeader() != null)
				headerRenderer = table.getTableHeader().getDefaultRenderer();
			if (headerRenderer != null) {
				final Component headerComp = headerRenderer.getTableCellRendererComponent(
						table, col.getHeaderValue(), false, false, -1, columnIndex);
				maxWidth = Math.max(headerComp.getPreferredSize().width, maxWidth);
			}
			col.setPreferredWidth(maxWidth + 2 * padding);
		}

		public static void copyToClipboard(final JTable table, final boolean includeHeaders) {
			final StringBuilder sb = new StringBuilder();
			final int[] selectedRows = table.getSelectedRows();
			final int[] selectedCols = table.getSelectedColumns();
			// Use all rows/cols if none selected
			final int[] rows = (selectedRows.length == 0)
					? IntStream.range(0, table.getRowCount()).toArray()
					: selectedRows;
			final int[] cols = (selectedCols.length == 0)
					? IntStream.range(0, table.getColumnCount()).toArray()
					: selectedCols;
			// Column headers
			if (includeHeaders) {
				for (int i = 0; i < cols.length; i++) {
					if (i > 0) sb.append('\t');
					sb.append(table.getColumnName(cols[i]));
				}
				sb.append('\n');
			}
			// Data rows
			for (final int row : rows) {
				for (int i = 0; i < cols.length; i++) {
					if (i > 0) sb.append('\t');
					try {
						final Object value = table.getValueAt(row, cols[i]);
						sb.append(value == null ? "" : value.toString());
					} catch (final Exception ignored) {
						// do nothing
					}
				}
				sb.append('\n');
			}
			// Copy to clipboard
			GuiUtils.Text.copyToClipboard(sb.toString().stripTrailing());
		}

		public static void assignSearchable(final JTable table,
		                                    final Function<Object, String> elementConverter,
		                                    final JPopupMenu menu) {
			final TableSearchable searchable = getSearchable(table, elementConverter);
			final JCheckBoxMenuItem findItem = new JCheckBoxMenuItem("Find...", IconFactory.menuIcon(GLYPH.SEARCH));
			findItem.addActionListener(e -> {
				if (table.getModel() == null || table.getModel().getRowCount() == 0) {
					GuiUtils.errorPrompt("The table is empty.");
					findItem.setSelected(false);
					return;
				}
				if (findItem.isSelected()) {
					searchable.setSearchLabel("Find (Type '?' for help):");
					searchable.setHideSearchPopupOnEvent(false);
					table.requestFocusInWindow();
					searchable.showPopup("");
				} else {
					searchable.hidePopup();
				}
			});
			searchable.addSearchableListener(e -> {
				if (e.getID() == SearchableEvent.SEARCHABLE_END) {
					findItem.setSelected(false);
				}
			});
			if (menu == null) return;
			if (menu.getComponentCount() > 0) menu.addSeparator();
			menu.add(findItem);
			//menu.addSeparator();
			final JMenu byColumnMenu = new JMenu("Find in Column");
			byColumnMenu.setIcon(IconFactory.menuIcon(GLYPH.SEARCH_ARROW));
			for (int i = 0; i < table.getColumnCount(); i++) {
				final int colIndex = i;
				final String header = Objects.toString(table.getColumnName(i), "").trim();
				if (header.isBlank()) continue;
				final JCheckBoxMenuItem colItem = new JCheckBoxMenuItem(header);
				colItem.addActionListener(e -> {
					searchable.setMainIndex(colIndex);
					searchable.setSearchLabel("Find ["+ header + "]:");
					table.requestFocusInWindow();
					searchable.showPopup("");
				});
				byColumnMenu.add(colItem);
			}
			menu.add(byColumnMenu);
		}

		private static TableSearchable getSearchable(final JTable table,
		                                             final Function<Object, String> elementConverter) {
			return new TableSearchable(table) {
				private boolean helpShowing = false;

				{
					setBackground(UIManager.getColor("TextField.background"));
					setForeground(UIManager.getColor("TextField.foreground"));
					setFromStart(false); // Start from selected row
					setRepeats(true); // Wrap around so all rows are searchable
					setCountMatch(false);
					setMainIndex(-1); // search all columns, not just one
					setMismatchForeground(Colors.errorColor());
					if (table.getRowCount() > 100) setSearchingDelay(200); //ms
				}

				@Override
				protected String convertElementToString(Object element) {
					if (elementConverter != null) {
						return elementConverter.apply(element);
					}
					return super.convertElementToString(element);
				}

				@Override
				protected boolean compare(Object element, final String searchingText) {
					final String query = Objects.toString(searchingText, "");
					if ("?".equals(query)) {
						if (!helpShowing) {
							helpShowing = true;
							SwingUtilities.invokeLater(() -> {
								hidePopup(); // Hide search
								showSearchHelp();
								helpShowing = false;
							});
						}
						return false;
					}
					switch (query.trim().toLowerCase()) {
						case "nan" -> { // Match non-numeric or actual NaN
							if (element == null) return true;
							if (element instanceof Number n) return Double.isNaN(n.doubleValue());
							try {
								Double.parseDouble(element.toString().trim());
								return false;
							} catch (final NumberFormatException e) {
								return true;
							}
						}
						case "empty", "null" -> { // Match empty/null cells
							return element == null || element.toString().isBlank();
						}
						case "inf" -> { // Match infinite values
							return element instanceof Number n && Double.isInfinite(n.doubleValue());
						}
						case "neg" -> {
							if (element instanceof Number n)
								return n.doubleValue() < 0;
							return false;
						}

						case "pos" -> {
							if (element instanceof Number n)
								return n.doubleValue() > 0;
							return false;
						}

						case "zero" -> {
							if (element instanceof Number n)
								return n.doubleValue() == 0;
							return false;
						}
						default -> {
							return super.compare(element, searchingText);
						}
					}
				}

				void showSearchHelp() {
					final String msg = """
						<html>
						<b>Search Tips:</b><br>
						<table cellpadding="4">
						<tr><td><b>empty</b></td><td>Empty/null cells</td></tr>
						<tr><td><b>inf</b></td><td>Infinite values</td></tr>
						<tr><td><b>nan</b></td><td>Non-numeric or NaN cells</td></tr>
						<tr><td><b>neg</b></td><td>Negative values</td></tr>
						<tr><td><b>pos</b></td><td>Positive values</td></tr>
						<tr><td><b>zero</b></td><td>Zero values</td></tr>
						</table>
						<br>
						<i>Press ↓/↑ keys to find next/previous match</i><br>
						<i>Press Esc to dismiss the search field</i><br>
						<i>Press any key to dismiss this tooltip</i>
						</html>
						""";
					SwingUtilities.invokeLater(() -> {
						final JDialog d = new GuiUtils().floatingMsg(msg, false);
						if (d == null) return;
						final AWTEventListener listener = e -> {
							if (e instanceof KeyEvent ke && ke.getID() == KeyEvent.KEY_PRESSED && ke.getKeyChar() != '?') {
								d.dispose();
							}
						};
						Toolkit.getDefaultToolkit().addAWTEventListener(listener, AWTEvent.KEY_EVENT_MASK);
						d.addWindowListener(new WindowAdapter() {
							@Override
							public void windowClosed(WindowEvent e) {
								Toolkit.getDefaultToolkit().removeAWTEventListener(listener);
								table.requestFocusInWindow();
								showPopup("");
							}
						});
					});
				}
			};
		}

		/**
		 * Auto-sizes the given column to fit its content, then freezes it
		 * by setting preferred, minimum, and maximum width to the same value.
		 *
		 * @param table       the table
		 * @param columnIndex the column index
		 * @param padding     extra pixels of padding
		 */
		public static void freezeColumnWidth(final JTable table, final int columnIndex, final int padding) {
			final javax.swing.table.TableColumn col = table.getColumnModel().getColumn(columnIndex);
			int maxWidth = 0;
			for (int row = 0; row < table.getRowCount(); row++) {
				final javax.swing.table.TableCellRenderer renderer = table.getCellRenderer(row, columnIndex);
				final Component comp = table.prepareRenderer(renderer, row, columnIndex);
				maxWidth = Math.max(comp.getPreferredSize().width + 1, maxWidth);
			}
			// Also consider the header
			final javax.swing.table.TableCellRenderer headerRenderer = col.getHeaderRenderer();
			if (headerRenderer != null) {
				final Component headerComp = headerRenderer.getTableCellRendererComponent(
						table, col.getHeaderValue(), false, false, -1, columnIndex);
				maxWidth = Math.max(headerComp.getPreferredSize().width, maxWidth);
			}
			final int frozen = maxWidth + padding;
			col.setPreferredWidth(frozen);
			col.setMinWidth(frozen);
			col.setMaxWidth(frozen);
		}

		/**
		 * Returns a JTable subclass that draws centered placeholder text when
		 * the table model is empty. Two lines are supported: a primary line and
		 * an optional secondary line rendered directly below it. Suppliers are
		 * used so that placeholder text can change dynamically (e.g., when
		 * filters are applied).
		 *
		 * @param model     the table model
		 * @param line1     supplier for the primary placeholder text (never {@code null})
		 * @param line2     supplier for the secondary placeholder text (may return {@code null})
		 * @return a JTable that paints the placeholder when it has no rows
		 */
		public static JTable tableWithPlaceholder(final javax.swing.table.TableModel model,
		                                          final Supplier<String> line1, final Supplier<String> line2) {
			final JTable table = new JTable(model) {
				@Override
				protected void paintComponent(final Graphics g) {
					super.paintComponent(g);
					if (getModel().getRowCount() == 0) {
						drawCenteredPlaceholder(this, (Graphics2D) g, line1.get(),
								(line2 != null) ? line2.get() : null);
					}
				}
			};
			// Required for placeholder to be visible when the table is empty
			table.setFillsViewportHeight(true);
			return table;
		}

		/**
		 * Scrolls a JTable to show its last row.
		 * <p>
		 * This implementation avoids using {@link JTable#getCellRect} with row indices. That
		 * can trigger "row index is bigger than sorter's row count" warnings when the table's
		 * {@link RowSorter} hasn't fully synchronized. Instead, we manipulate the viewport.
		 * </p>
		 * <p>
		 * The double {@link SwingUtilities#invokeLater} ensures that:
		 * <ol>
		 *   <li>1st pass: {@code revalidate()} triggers layout recalculation for any newly added rows</li>
		 *   <li>2nd pass: scrolling occurs after layout is complete, so {@code table.getHeight()}
		 *       reflects the actual table size including new rows</li>
		 * </ol>
		 *
		 * @param table the table to scroll (must be inside a {@link JScrollPane})
		 */
		public static void scrollToBottom(final JTable table) {
			SwingUtilities.invokeLater(() -> {
				table.revalidate();
				SwingUtilities.invokeLater(() -> {
					try {
						final Container parent = table.getParent();
						if (parent instanceof JViewport viewport) {
							final int tableHeight = table.getHeight();
							final int viewHeight = viewport.getHeight();
							if (tableHeight > viewHeight) {
								viewport.setViewPosition(new Point(0, tableHeight - viewHeight));
							}
						}
						table.repaint();
					} catch (final Exception ignored) {
						// Fail silently
					}
				});
			});
		}

		/**
		 * Enhances a SciJava-managed table display with conveniences (close shortcut, save menu).
		 * Fails silently if the display cannot be found or enhanced.
		 *
		 * @param table the SNTTable being displayed
		 * @param windowTitle the title of the display window to find
		 */
		public static void enhanceTableDisplay(final SNTTable table, final String windowTitle) {
			enhanceTableDisplay(table, windowTitle, 0);
		}

		private static void enhanceTableDisplay(final SNTTable table, final String windowTitle, final int attempt) {
			SwingUtilities.invokeLater(() -> {
				try {
					final JFrame frame = findWindowWithTitle(windowTitle);
					if (frame == null) {
						// Display may not be realized yet; retry up to 3 times
						if (attempt < 3) {
							enhanceTableDisplay(table, windowTitle, attempt + 1);
						}
						return;
					}
					Windows.addCloseShortcut(frame);
					final JTable jTable = findComponent(frame, JTable.class);
					if (jTable != null) {
						final JPopupMenu menu = enhanceTablePopupMenu(table, jTable);
						assignSearchable(jTable, null, menu);
						frame.setName(SNTTable.class.getName());
					}
				} catch (final Throwable ignored) {
					// Fail silently
				}
			});
		}

		private static JPopupMenu enhanceTablePopupMenu(final SNTTable sntTable, final JTable jTable) {
			if (sntTable == null || jTable == null) return null;
			JPopupMenu menu = jTable.getComponentPopupMenu();
			if (menu == null) {
				menu = new JPopupMenu();
				jTable.setComponentPopupMenu(menu);
			}
			if (menu.getComponentCount() > 0) menu.addSeparator();
			menu.add(MenuItems.copy(jTable, true));
			menu.add(MenuItems.copy(jTable, false));

			final boolean addSummarize = !hasMenuItem(menu, "Summarize");
			final boolean addHistogram = !hasMenuItem(menu, "Frequency Distribution(s)...");
			if (addSummarize || addHistogram) menu.addSeparator();
			if (addSummarize) menu.add(MenuItems.summarize(() -> sntTable, jTable));
			if (addSummarize) menu.add(MenuItems.distribution(() -> sntTable));

			if (!hasMenuItem(menu, "Save As...")) {
				if (menu.getComponentCount() > 0) menu.addSeparator();
				menu.add(MenuItems.save(() -> sntTable, jTable));
			}
			return menu;
		}

		private static boolean hasMenuItem(final JPopupMenu menu, final String text) {
			for (final Component comp : menu.getComponents()) {
				if (comp instanceof JMenuItem jmi && text.equals(jmi.getText())) {
					return true;
				}
			}
			return false;
		}

		private static JFrame findWindowWithTitle(final String title) {
			final Window[] windows = Window.getWindows(); //  returns windows in the order they were created
			for (int i = windows.length - 1; i >= 0; i--) {
				// iterate in reverse order so that in case of non-unique titles the latest is retrieved
				final Window window = windows[i];
				if (window instanceof JFrame && window.isVisible()  && title.equals(((JFrame) window).getTitle())) {
					return (JFrame) window;
				}
			}
			return null;
		}

		public static void closeAllTables() {
			try {
				final Window[] windows = Window.getWindows();
				for (final Window window : windows) {
					if (window instanceof JFrame frame && SNTTable.class.getName().equals(frame.getName())) {
						frame.dispose();
					}
				}
			} catch (final Throwable ignored) {
				// Fail silently
			}
		}

		/**
		 * Stateful helper that extracts a {@link JScrollPane} from its current
		 * parent into a free-floating, modeless {@link JDialog}, and re-attaches
		 * it on demand. Designed for "Detach Table / Dock Table" UI patterns.
		 * <p>
		 * Because Swing layouts (notably {@code GridBagLayout}) don't preserve
		 * per-component constraints across {@code remove}/{@code add}, the
		 * {@code redocker} callback supplied by the caller is responsible for
		 * re-adding the scroll pane to its original parent with the appropriate
		 * constraints.
		 * <p>
		 * Closing the detached dialog (window-close button) triggers a dock.
		 *
		 * @see #installMenuItem(JPopupMenu)
		 */
		public static class DetachableTable {

			private final JScrollPane scroll;
			private final String detachedTitle;
			private final Runnable redocker;
			private final Dimension detachedSize;
			private JDialog dialog;

			/**
			 * @param scroll        the scroll pane that wraps the JTable
			 * @param detachedTitle title for the detached {@link JDialog}
			 * @param redocker      caller-supplied logic that re-adds
			 *                      {@code scroll} to its original parent with
			 *                      the correct layout constraints; called once
			 *                      per dock (including when the user closes
			 *                      the detached window)
			 */
			public DetachableTable(final JScrollPane scroll, final String detachedTitle,
			                       final Runnable redocker) {
				this(scroll, detachedTitle, redocker, new Dimension(500, 240));
			}

			/**
			 * @param detachedSize initial size of the detached {@link JDialog}
			 *                     (e.g. {@code new Dimension(500, 240)})
			 */
			public DetachableTable(final JScrollPane scroll, final String detachedTitle,
			                       final Runnable redocker, final Dimension detachedSize) {
				this.scroll = scroll;
				this.detachedTitle = detachedTitle;
				this.redocker = redocker;
				this.detachedSize = detachedSize;
			}

			/** @return {@code true} when the table is currently floating in its own dialog. */
			public boolean isDetached() {
				return dialog != null;
			}

			/** Detaches into a floating dialog. No-op if already detached. */
			public void detach() {
				if (isDetached()) return;
				final Container parent = scroll.getParent();
				final Window owner = SwingUtilities.getWindowAncestor(scroll);
				if (parent != null) {
					parent.remove(scroll);
					parent.revalidate();
					parent.repaint();
				}
				dialog = new JDialog(owner instanceof Frame f ? f : null, detachedTitle, false);
				dialog.getRootPane().putClientProperty("Window.style", "small");
				dialog.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
				dialog.addWindowListener(new WindowAdapter() {
					@Override
					public void windowClosing(final WindowEvent e) {
						dock();
					}
				});
				dialog.getContentPane().add(scroll, BorderLayout.CENTER);
				if (detachedSize != null) dialog.setSize(detachedSize);
				else dialog.pack();
				if (owner != null) dialog.setLocationRelativeTo(owner);
				dialog.setVisible(true);
			}

			/** Re-attaches via the caller's {@code redocker}. No-op if already docked. */
			public void dock() {
				if (!isDetached()) return;
				dialog.getContentPane().remove(scroll);
				dialog.dispose();
				dialog = null;
				if (redocker != null) redocker.run();
			}

			/** Convenience: {@link #dock()} when detached, {@link #detach()} otherwise. */
			public void toggle() {
				if (isDetached()) dock(); else detach();
			}

			/**
			 * Adds a "Detach Table" / "Dock Table" toggle item to the given
			 * popup menu. The label is kept in sync via a
			 * {@link javax.swing.event.PopupMenuListener}, so closing the
			 * detached dialog with its window-close button is reflected next
			 * time the popup opens.
			 *
			 * @param menu the popup to append the item to
			 * @return the installed {@link JMenuItem} (already added to {@code menu})
			 */
			public JMenuItem installMenuItem(final JPopupMenu menu) {
				final JMenuItem item = new JMenuItem("Detach Table",
						IconFactory.menuIcon(IconFactory.GLYPH.EXTERNAL_LINK));
				item.addActionListener(e -> {
					toggle();
					item.setText(isDetached() ? "Dock Table" : "Detach Table");
				});
				menu.add(item);
				menu.addPopupMenuListener(new javax.swing.event.PopupMenuListener() {
					@Override
					public void popupMenuWillBecomeVisible(final javax.swing.event.PopupMenuEvent e) {
						item.setText(isDetached() ? "Dock Table" : "Detach Table");
					}
					@Override public void popupMenuWillBecomeInvisible(final javax.swing.event.PopupMenuEvent e) {}
					@Override public void popupMenuCanceled(final javax.swing.event.PopupMenuEvent e) {}
				});
				return item;
			}
		}

		/**
		 * Common "Deselect / Select All" toggle menu item. Clears the
		 * selection if any rows are selected; otherwise selects every row.
		 *
		 * @param table    the table whose selection is toggled
		 * @param onChange optional callback invoked after the selection
		 *                 mutates (e.g., for recording / scripting);
		 *                 may be {@code null}
		 */
		public static JMenuItem deselectSelectAllMenuItem(final JTable table, final Runnable onChange) {
			final JMenuItem mi = new JMenuItem("Deselect / Select All",
					IconFactory.menuIcon(IconFactory.GLYPH.CHECK_DOUBLE));
			mi.addActionListener(e -> {
				if (table.getSelectedRows().length > 0) {
					table.clearSelection();
				} else if (table.getRowCount() > 0) {
					table.setRowSelectionInterval(0, table.getRowCount() - 1);
				}
				if (onChange != null) onChange.run();
			});
			return mi;
		}

		/**
		 * Restores the table's column order to match the model order (in
		 * case the user dragged columns around).
		 */
		public static void resetColumnOrder(final JTable table) {
			final javax.swing.table.TableColumnModel cm = table.getColumnModel();
			final javax.swing.table.TableModel m = table.getModel();
			if (cm == null || m == null) return;
			for (int i = 0; i < m.getColumnCount(); i++) {
				final int loc = cm.getColumnIndex(m.getColumnName(i));
				if (loc != i) cm.moveColumn(loc, i);
			}
		}

		/**
		 * Applies a sequence of preferred column widths to the table, each
		 * expressed as a fraction of the current total column width. If
		 * fewer fractions are supplied than the table has columns, the
		 * trailing columns are left untouched.
		 *
		 * @param table          the table to resize
		 * @param widthFractions fractions of the total column width
		 *                       (e.g. {@code 0.10f, 0.20f, …}); ignored
		 *                       when {@code null} or empty
		 */
		public static void resizeColumns(final JTable table, final float... widthFractions) {
			if (widthFractions == null || widthFractions.length == 0) return;
			final javax.swing.table.TableColumnModel cm = table.getColumnModel();
			final int total = cm.getTotalColumnWidth();
			final int n = Math.min(cm.getColumnCount(), widthFractions.length);
			for (int i = 0; i < n; i++) {
				cm.getColumn(i).setPreferredWidth(Math.round(widthFractions[i] * total));
			}
		}

		/**
		 * "Resize/Reset Columns" menu item that {@linkplain #resetColumnOrder
		 * restores model column order} and then
		 * {@linkplain #resizeColumns applies width fractions}.
		 *
		 * @param table          the table to act on
		 * @param onAction       optional callback fired after the operation
		 *                       (e.g., for recording); may be {@code null}
		 * @param widthFractions fractions used by the resize step; pass an
		 *                       empty array to only restore column order
		 */
		public static JMenuItem resetAndResizeColumnsMenuItem(final JTable table,
		                                                      final Runnable onAction,
		                                                      final float... widthFractions) {
			final JMenuItem mi = new JMenuItem("Resize/Reset Columns",
					IconFactory.menuIcon(IconFactory.GLYPH.RESIZE));
			mi.addActionListener(e -> {
				resetColumnOrder(table);
				resizeColumns(table, widthFractions);
				if (onAction != null) onAction.run();
			});
			return mi;
		}

	}

	/**
	 * Draws one or two lines of centered placeholder text over the visible
	 * area of a component, in the disabled color.
	 *
	 * @param c         the component being painted
	 * @param g2        the graphics context of the component
	 * @param primary   the primary line (never {@code null})
	 * @param secondary the secondary line, drawn below the primary one (may be {@code null})
	 */
	private static void drawCenteredPlaceholder(final JComponent c, final Graphics2D g2,
	                                            final String primary, final String secondary) {
		setRenderingHints(g2);
		g2.setColor(IconFactory.disabledColor());
		final FontMetrics fm = g2.getFontMetrics();
		final int lineH = fm.getHeight();
		final int totalH = (secondary != null) ? lineH * 2 : lineH;
		final Rectangle visible = c.getVisibleRect();
		final int y1 = visible.y + (visible.height - totalH) / 2 + fm.getAscent();
		g2.drawString(primary, visible.x + (visible.width - fm.stringWidth(primary)) / 2, y1);
		if (secondary != null) {
			g2.drawString(secondary, visible.x + (visible.width - fm.stringWidth(secondary)) / 2, y1 + lineH);
		}
	}

	/** Utility methods for {@link JList}s. */
	public static class Lists {

		private Lists() {
		}

		/**
		 * Returns a JList that draws centered placeholder text when its model
		 * is empty. The supplier allows the text to change dynamically.
		 *
		 * @param model       the list model
		 * @param placeholder supplier for the placeholder text (never {@code null})
		 * @param <E>         the type of the list elements
		 * @return a JList that paints the placeholder when it has no elements
		 */
		public static <E> JList<E> listWithPlaceholder(final ListModel<E> model,
		                                               final Supplier<String> placeholder) {
			return new JList<>(model) {
				@Override
				protected void paintComponent(final Graphics g) {
					super.paintComponent(g);
					if (getModel().getSize() == 0) {
						drawCenteredPlaceholder(this, (Graphics2D) g, placeholder.get(), null);
					}
				}
			};
		}
	}

	/** Utility methods for expanding, collapsing, and scrolling {@link JTree}s. */
	public static class Trees {

		private Trees() {}

		public static void collapseAllNodes(final javax.swing.JTree tree) {
			final int row1 = (tree.isRootVisible()) ? 1 : 0;
			for (int i = row1; i < tree.getRowCount(); i++)
				tree.collapseRow(i);
		}

		public static void expandAllNodes(final javax.swing.JTree tree) {
			for (int i = 0; i < tree.getRowCount(); i++) tree.expandRow(i);
		}

		public static void scrollToLastRow(final javax.swing.JTree tree) {
			int lastRow = tree.getRowCount() - 1;
			if (lastRow >= 0) {
				tree.scrollRowToVisible(lastRow);
			}
		}

		public static void expandToLevel(final javax.swing.JTree tree, final int level) {
			final DefaultMutableTreeNode root = (DefaultMutableTreeNode) tree.getModel().getRoot();
			expandToLevel(tree, new TreePath(root), level);
		}

		private static void expandToLevel(final javax.swing.JTree tree, final TreePath parentPath, final int level) {
			final DefaultMutableTreeNode node = (DefaultMutableTreeNode) parentPath.getLastPathComponent();
			if (node.getLevel() < level) {
				tree.expandPath(parentPath);
				final Enumeration<? extends TreeNode> children = node.children();
				while (children.hasMoreElements()) {
					final DefaultMutableTreeNode child = (DefaultMutableTreeNode) children.nextElement();
					expandToLevel(tree, parentPath.pathByAddingChild(child), level);
				}
			}
		}

		public static void collapseNodesOfSameLevel(final javax.swing.JTree tree, final TreePath path) {
			final DefaultMutableTreeNode root = (DefaultMutableTreeNode)tree.getModel().getRoot();
			final DefaultMutableTreeNode node = (DefaultMutableTreeNode) path.getLastPathComponent();
			collapseNodesByLevel(tree, new TreePath(root), node.getLevel());
		}

		public static void expandNodesOfSameLevel(final javax.swing.JTree tree, final TreePath path) {
			final DefaultMutableTreeNode root = (DefaultMutableTreeNode)tree.getModel().getRoot();
			final DefaultMutableTreeNode node = (DefaultMutableTreeNode) path.getLastPathComponent();
			expandNodesByLevel(tree, new TreePath(root), node.getLevel());
		}

		private static void collapseNodesByLevel(final JTree tree, final TreePath path, int level) {
			final DefaultMutableTreeNode node = (DefaultMutableTreeNode) path.getLastPathComponent();
			if (node.getLevel() == level) {
				tree.collapsePath(path);
			}
			if (node.getChildCount() >= 0) {
				final Enumeration<? extends TreeNode> e = node.children();
				while (e.hasMoreElements()) {
					final DefaultMutableTreeNode childNode = (DefaultMutableTreeNode) e.nextElement();
					collapseNodesByLevel(tree, path.pathByAddingChild(childNode), level);
				}
			}
		}

		private static void expandNodesByLevel(final JTree tree, final TreePath path, int level) {
			final DefaultMutableTreeNode node = (DefaultMutableTreeNode) path.getLastPathComponent();
			if (node.getDepth() == level) {
				tree.expandPath(path);
			}
			if (node.getChildCount() >= 0) {
				final Enumeration<? extends TreeNode> e = node.children();
				while (e.hasMoreElements()) {
					final DefaultMutableTreeNode childNode = (DefaultMutableTreeNode) e.nextElement();
					expandNodesByLevel(tree, path.pathByAddingChild(childNode), level);
				}
			}
		}

		/**
		 * Centers the row for {@code path} in its enclosing viewport in a single move.
		 *
		 * @param tree the tree being scrolled
		 * @param path the path to center in view
		 */
		public static void scrollDirectlyTo(final JTree tree, final TreePath path) {
			tree.makeVisible(path); // expand collapsed ancestors, no scrolling yet
			final Rectangle bounds = tree.getPathBounds(path);
			if (bounds == null) return;
			if (tree.getParent() instanceof JViewport viewport) {
				final int y = Math.max(0, bounds.y - (viewport.getExtentSize().height - bounds.height) / 2);
				viewport.setViewPosition(new Point(0, y));
			} else {
				tree.scrollRectToVisible(bounds);
			}
		}

	}

	/** Utility methods for creating and styling {@link JButton}s, including SNT's notification and options buttons. */
	public static class Buttons {

		private Buttons() {}

		/** Default LUT choices offered by {@link #ColorTableButton}. */
		private static final String[] DEFAULT_LUTS =
				{"Distinct", "Fire", "Ice", "Plasma", "Red-Green", "Spectrum", "Viridis"};


		public static void addToGroup(final List<AbstractButton> buttons) {
			final ButtonGroup buttonGroup = new ButtonGroup();
			for (final AbstractButton button : buttons) buttonGroup.add(button);
		}

		public static void setLeadingText(final AbstractButton button, final String text) {
			button.setText(text);
			button.setHorizontalTextPosition(SwingConstants.LEFT);
		}

		public static ButtonGroup noneSelectedButtonGroup() {
            return new ButtonGroup() {

                @Override
                public void setSelected(final ButtonModel model, final boolean selected) {
                    if (selected) { // https://stackoverflow.com/a/22227537
                        super.setSelected(model, true);
                    } else {
                        clearSelection();
                    }
                }
            };
		}

		/**
		 * Convenience variant of {@link #ColorTableButton(float, Consumer, String[], String, JMenuItem...)}
		 * using the {@link #DEFAULT_LUTS} choices.
		 */
		public static OptionsButton ColorTableButton(final float scalingFactor,
		                                             final Consumer<String> colorTableAction,
		                                             final String selected,
		                                             final JMenuItem... extraItems) {
			return ColorTableButton(scalingFactor, colorTableAction, DEFAULT_LUTS, selected, extraItems);
		}

		/**
		 * Builds a dropdown button whose popup lists color-table choices as a mutually
		 * exclusive group. The supplied action is invoked with the chosen name whenever a
		 * selection is made; any {@code extraItems} are appended below a separator.
		 *
		 * @param scalingFactor   icon scaling factor
		 * @param colorTableAction action applied with the selected choice (may be null)
		 * @param choices         the color-table names to offer
		 * @param selected        the name to pre-check (may be null for none)
		 * @param extraItems      optional app-specific items appended after a separator
		 */
		public static OptionsButton ColorTableButton(final float scalingFactor,
		                                             final Consumer<String> colorTableAction,
		                                             final String[] choices, final String selected,
		                                             final JMenuItem... extraItems) {
			final JPopupMenu popupMenu = new JPopupMenu();
			MenuItems.addSeparator(popupMenu, "Color Scheme:");
			final ButtonGroup bg = new ButtonGroup();
			for (final String choice : choices) {
				final JCheckBoxMenuItem menuItem = new JCheckBoxMenuItem(choice);
				// Set state before registering the listener: setSelected(true) fires an
				// ItemEvent, which would otherwise trigger the action during construction
				menuItem.setSelected(choice.equals(selected));
				bg.add(menuItem);
				popupMenu.add(menuItem);
				menuItem.addItemListener(e -> {
					if (e.getStateChange() == ItemEvent.SELECTED && colorTableAction != null)
						colorTableAction.accept(choice);
				});
			}
			if (extraItems != null && extraItems.length > 0) {
				popupMenu.addSeparator();
				for (final JMenuItem item : extraItems) {
					if (item.getText() != null && item.getText().equalsIgnoreCase("separator"))
						popupMenu.addSeparator();
					else
						popupMenu.add(item);
				}
			}
			return OptionsButton(IconFactory.GLYPH.COLOR2, scalingFactor, popupMenu);
		}

		public static OptionsButton OptionsButton(final IconFactory.GLYPH glyph, final float scalingFactor, final JPopupMenu menu) {
			return OptionsButton(glyph, IconFactory.defaultColor(), scalingFactor, menu, true);
		}

		public static OptionsButton OptionsButton(final IconFactory.GLYPH glyph, final Color color, final float scalingFactor, final JPopupMenu menu,
												  final boolean dropdownIndicator) {
			return new OptionsButton(glyph, (color == null) ? IconFactory.defaultColor() : color, scalingFactor, menu, dropdownIndicator);
		}

		public static OptionsButton OptionsButton(final String text, final JPopupMenu menu, final boolean dropdownIndicator) {
			return new OptionsButton(text, menu, dropdownIndicator);
		}

		public static JButton OptionsButton(final String text, IconFactory.GLYPH glyph, final Color color, final float scalingFactor, final JPopupMenu menu) {
			return new OptionsButtonWithText(text, glyph, (color == null) ? IconFactory.defaultColor() : color, scalingFactor, menu);
		}

		 /** A {@link JButton} that shows an attached {@link JPopupMenu} of options when clicked. */
		 public static class OptionsButton extends JButton {
			 public final JPopupMenu popupMenu;

			 private OptionsButton(final IconFactory.GLYPH glyph, final Color color, final float scalingFactor, final JPopupMenu popupMenu,
								   final boolean dropdownIndicator) {
				 super((dropdownIndicator)
						 ? IconFactory.dropdownMenuIcon(glyph, scalingFactor, color)
						 : IconFactory.buttonIcon(glyph, color, scalingFactor));
				 this.popupMenu = popupMenu;
				 setDisabledIcon(IconFactory.dropdownMenuIcon(glyph, scalingFactor, IconFactory.disabledColor()));
				 assignPopup(popupMenu);
			 }

			 private OptionsButton(final String text, final JPopupMenu popupMenu, final boolean dropdownIndicator) {
				 super(text);
				 if (dropdownIndicator) {
					 setIcon(UIManager.getIcon("Tree.expandedIcon"));
					 setHorizontalTextPosition(SwingConstants.LEFT);
				 }
				 this.popupMenu = popupMenu;
				 assignPopup(popupMenu);
			 }

			 private void assignPopup(final JPopupMenu popupMenu) {
				 // Store a back-reference so callers can locate this button from the popup alone
				 // (getInvoker() is only set at show() time, i.e. after the first click)
				 popupMenu.putClientProperty("owner", this);
				 addActionListener(e -> popupMenu.show(this, this.getWidth() / 2, this.getHeight() / 2));
			 }
		 }

		private static class OptionsButtonWithText extends JButton {

			private final JLabel leftIcon, centerText, rightIcon;

			private OptionsButtonWithText(final String text, final IconFactory.GLYPH glyph, final Color color,
										  final float scalingFactor, final JPopupMenu popupMenu) {
				super();
				leftIcon = new JLabel(IconFactory.buttonIcon(glyph, color, scalingFactor));
				leftIcon.setDisabledIcon(IconFactory.buttonIcon(glyph, IconFactory.disabledColor(), scalingFactor));
				centerText = new JLabel(text);
				final Icon dropDownIcon = UIManager.getIcon("Tree.expandedIcon");
				rightIcon = new JLabel(dropDownIcon);
				rightIcon.setDisabledIcon(dropDownIcon);
				// Fixed-size group, centered in the button: the labels never wrap or shrink
				// when the container is resized, as with a regular JButton
				final JPanel content = new JPanel() {
					@Override
					public Dimension getMinimumSize() {
						return getPreferredSize();
					}
					@Override
					public Dimension getMaximumSize() {
						return getPreferredSize();
					}
				};
				content.setOpaque(false);
				content.setLayout(new BoxLayout(content, BoxLayout.X_AXIS));
				final int gap = Math.max(4, getIconTextGap());
				content.add(leftIcon);
				content.add(Box.createHorizontalStrut(gap));
				content.add(centerText);
				content.add(Box.createHorizontalStrut(gap));
				content.add(rightIcon);
				setLayout(new GridBagLayout());
				add(content); // default constraints: centered, not resized
				popupMenu.putClientProperty("owner", this);
				addActionListener(e -> popupMenu.show(this, this.getWidth() / 2, this.getHeight() / 2));
			}

			@Override
			public void setEnabled(final boolean b) {
				super.setEnabled(b);
				leftIcon.setEnabled(b);
				centerText.setEnabled(b);
				rightIcon.setEnabled(b);
			}

		}

		public static JButton help(final String url) {
			final JButton button = new JButton();
			button.putClientProperty(FlatClientProperties.BUTTON_TYPE, FlatClientProperties.BUTTON_TYPE_HELP);
			if (url != null) button.addActionListener(e -> GuiUtils.openURL(url));
			return button;
		}

		/**
		 * Creates a "notification center" bell button reflecting the (single, process-wide) pending-notices
		 * queue (see {@link Notices#queueNotice}): badged with a small corner dot whenever a notice is
		 * queued, and, on click, listing (and letting the user dismiss/act on) whatever is currently pending.
		 * Add the returned button to a toolbar/panel; icon state, badge, and popup are all wired automatically
		 *
		 * @return the fully wired button
		 */
		public static JButton notificationCenterButton(final Color color, final float scalingFactor) {
			final Icon bellIcon = IconFactory.buttonIcon(GLYPH.BELL, color, scalingFactor);
			final JButton button = new JButton(bellIcon);
			final Icon bellBadgedIcon = IconFactory.notificationIcon(bellIcon, Colors.errorColor(),
					button.getBackground());
			final Runnable refresh = () -> {
				button.setIcon((Notices.hasPendingNotices()) ? bellBadgedIcon : bellIcon);
				button.setToolTipText("Notifications");
			};
			Notices.setNotificationsListener(refresh);
			refresh.run();
			button.addActionListener(e -> showNotificationCenterPopup(button));
			return button;
		}

		/**
		 * Popup shown by {@link #notificationCenterButton(Color, float)}. Clicking a listed notice dismisses only
		 * that notice (not the whole queue), so an unrelated notice the user hasn't seen yet isn't silently
		 * swept away along with it. The most recently queued notice is listed first, and a "Clear All" is appended
		 * so the whole queue can be dismissed in one go.
		 */
		private static void showNotificationCenterPopup(final JButton invoker) {
			final List<Notices.PendingNotice> notices = Notices.getPendingNotices();
			final JPopupMenu popup = new JPopupMenu();
			if (notices.isEmpty()) {
				popup.add(noticeToLabel(new Notices.PendingNotice("<HTML>You are all caught up.<br>" +
						"Suggestions, events, and warnings will appear here",
						null, null), null));
			} else {
				// notices is oldest-first (arrival order); walk it backwards so the newest is listed first
				for (int i = notices.size() - 1; i >= 0; i--) {
					if (i < notices.size() - 1) popup.addSeparator();
					final Notices.PendingNotice notice = notices.get(i);
					// A plain JLabel doesn't auto-close the popup on click
					final Runnable onClick = () -> {
						Notices.dismissPendingNotice(notice);
						popup.setVisible(false);
						if (notice.action() != null) notice.action().run();
					};
					popup.add(noticeToLabel(notice, onClick));
				}
				popup.addSeparator();
				final JMenuItem clearAllItem = new JMenuItem("Clear All", IconFactory.menuIcon(GLYPH.TRASH));
				clearAllItem.addActionListener(e -> Notices.clearPendingNotices());
				popup.add(clearAllItem);
			}
			popup.show(invoker, invoker.getWidth() / 2, invoker.getHeight() / 2);
		}

		/**
		 * Target pixel width (per line) for a plain-text (non-HTML) notice, so a long notice does not dwarf the
		 * short, hand-authored HTML notices sharing the same popup. See {@link #noticeToLabel}
		 */
		private static final int NOTICE_MAX_WIDTH = 500;

		/**
		 * Number of lines a plain-text notice may wrap onto before being truncated. Generous on purpose: a notice
		 * that is only a word or two over a single line's worth still displays in full instead of being cut down
		 * to one line, while a pathologically long message (e.g., a runaway loop's worth of near-identical text)
		 * is still bounded rather than growing the popup indefinitely
		 */
		private static final int NOTICE_MAX_LINES = 3;

		private static JLabel noticeToLabel(final Notices.PendingNotice notice, final Runnable onClick) {
			final boolean enabled = notice.url() != null || notice.action() != null || onClick != null;
			final boolean isHtml = notice.html().startsWith("<HTML>") || notice.html().startsWith("<html>");
			// Hand-authored notices (version updates, tour prompt, CurationManager, etc.) are already curated,
			// trusted HTML and are rendered as-is. Plain-text notices (from SNTUtils.warn()/error(), which can be
			// of any length and contain arbitrary characters, e.g., a file path) are truncated (on a word boundary,
			// measuring the raw text) to a generous multi-line budget, THEN escaped and wrapped in HTML so they
			// wrap instead of overflowing -- escaping has to happen after truncation, not before, since cutting an
			// already-escaped string at a character offset risks slicing an entity (e.g., "&amp;") in half
			final String display;
			String tooltip = null;
			if (isHtml) {
				display = notice.html();
			} else {
				final String raw = notice.html();
				final String truncated = Text.truncateToWidth(raw, NOTICE_MAX_WIDTH * NOTICE_MAX_LINES);
				display = Text.wrapHtml(Text.escapeHtml(truncated));
				if (!truncated.equals(raw)) tooltip = Text.wrapHtml(Text.escapeHtml(raw)); // full text, still wrapped
			}
			final JLabel label = GuiUtils.leftAlignedLabel(display, notice.url(), onClick, enabled);
			if (tooltip != null) label.setToolTipText(tooltip);
			label.setBorder(new EmptyBorder(4, 8, 4, 8));
			switch (notice.logLevel()) {
				case LogLevel.ERROR -> label.setIcon(IconFactory.accentIcon(Colors.errorColor(), true));
				case LogLevel.WARN -> label.setIcon(IconFactory.accentIcon(Colors.warningColor(), true));
				default -> label.setIcon(IconFactory.accentIcon(Colors.infoColor(), true));
			}
			return label;
		}

		/**
		 * Buttons controlling an onboarding tour (see {@link CalloutManager}): a button that starts or advances the
		 * tour, and a pause/resume toggle that is only visible while the tour is running. Both are kept in sync with
		 * the tour's state, however it changes (e.g., Escape pausing it)
		 *
		 * @param group   the {@link CalloutManager} group the tour callouts were registered under
		 * @param subject what the tour is about, used in the tooltip (e.g., "the viewer's interface")
		 * @param onStart task that starts the tour (or advances it, if already running)
		 * @return a two-element array: the start/advance button and the pause/resume toggle
		 */
		public static JComponent[] calloutTourControls(final Object group, final String subject,
		                                               final Runnable onStart) {
			final Icon tourOnIcon = IconFactory.doubleIcon(GLYPH.PERSON_CHALKBOARD, GLYPH.CIRCLE_RIGHT,
					1f, IconFactory.selectedColor(), 2);
			final Icon tourOffIcon = IconFactory.buttonIcon(GLYPH.PERSON_CHALKBOARD, IconFactory.secondaryColor(), 1f);
			final String startTip = "<html>Start the onboarding tour of " + subject + "</html>";
			final JButton tour = new JButton(tourOffIcon);
			tour.setDisabledIcon(IconFactory.doubleIcon(GLYPH.PERSON_CHALKBOARD, GLYPH.CIRCLE_RIGHT,
					1f, IconFactory.disabledColor(), 2));
			tour.setToolTipText(startTip);
			tour.addActionListener(e -> onStart.run());
			// only visible while the tour is playing: icon shows the action a click takes (pause)
			final JToggleButton pause = new JToggleButton();
			IconFactory.assignIcon(pause, GLYPH.PAUSE, GLYPH.PLAY, IconFactory.selectedColor(), 1f);
			pause.setVisible(false);
			pause.setToolTipText("<html>Pause/resume tour (or press Escape)</html>");
			pause.addItemListener(e -> {
				if (e.getStateChange() == ItemEvent.SELECTED)
					CalloutManager.pause(group);
				else
					CalloutManager.resume(group);
			});
			CalloutManager.addStateListener(() -> {
				final boolean active = CalloutManager.isActive(group);
				final boolean paused = CalloutManager.isPaused(group);
				tour.setIcon(active ? tourOnIcon : tourOffIcon);
				tour.setToolTipText(active ? "<html>Move to next callout</html>" : startTip);
				tour.setEnabled(!paused);
				pause.setVisible(active);
				pause.setSelected(paused);
			}, group);
			return new JComponent[] { tour, pause };
		}

		public static JButton keyboardCheatSheetButton(final Color color, final float scalingFactor) {
			final String fallbackURL = "https://imagej.net/plugins/snt/key-shortcuts";
			final JButton button = new JButton(IconFactory.buttonIcon(GLYPH.KEYBOARD, color, scalingFactor));
			button.setToolTipText("List keyboard shortcuts");
			button.addActionListener(e -> {
				final ClassLoader classloader = Thread.currentThread().getContextClassLoader();
				final InputStream is = classloader.getResourceAsStream("gui/SNT-Keyboard-Shortcuts.html");
                try (is) {
                    try {
                        if (is == null) {
                            errorPrompt("Could not find cheatsheet. Visit " + fallbackURL);
                            return;
                        }
						final Path dir = Paths.get(System.getProperty("java.io.tmpdir"));
                        final Path tmp = Files.createTempFile(dir, "snt-shortcuts-", ".html");
                        final String html = new String(is.readAllBytes(), StandardCharsets.UTF_8)
                                .replace("__SNT_VERSION__", SNTUtils.VERSION);
                        Files.writeString(tmp, html, StandardCharsets.UTF_8);
                        tmp.toFile().deleteOnExit();
						// On ubuntu w/ sandboxed firefox snap (default browser) file permissions errors
						// occur when using Desktop.open() to open the html file the temp directory. This
						// uses xdg-open which bypasses that, and works on all platforms
                        ij.plugin.BrowserLauncher.openURL(tmp.toUri().toString());
                    } catch (final IOException | UnsupportedOperationException ex) {
                        errorPrompt("Could not open cheatsheet. Visit " + fallbackURL);
                    }
                } catch (final IOException ignored) {
                }
			});
			return button;
		}

		public static JButton undo() {
			return undo((Action) null);
		}

		public static JButton undo(final Action action) {
			final JButton button = (action == null) ? new JButton() : new JButton(action);
			makeSmallBorderless(button, GLYPH.UNDO, UIManager.getColor("Spinner.buttonArrowColor"));
			return button;
		}

		/**
		 * Convenience variant of {@link #undo()} for the common "reset to default" button: builds the
		 * borderless undo-styled button and assigns it the given tooltip in one call, instead of the
		 * two-line {@code undo()}/{@code setToolTipText(...)} pair repeated across several dialogs.
		 *
		 * @param tooltip the tooltip text (may be HTML), or null for none
		 */
		public static JButton undo(final String tooltip) {
			final JButton button = undo();
			if (tooltip != null) button.setToolTipText(tooltip);
			return button;
		}

		public static JButton sync(final boolean borderless) {
			final JButton button = new JButton();
			if (borderless)
				makeSmallBorderless(button, GLYPH.SYNC, UIManager.getColor("Spinner.buttonArrowColor"));
			else
				IconFactory.assignIcon(button, GLYPH.SYNC, UIManager.getColor("Spinner.buttonArrowColor"), .8f);
			return button;
		}

		/**
		 * Small borderless icon button styled to sit next to a spinner. Used by the Curation Assistant's per-check
		 * histogram popups, but generic.
		 */
		public static JButton histogram() {
			final JButton button = new JButton();
			makeSmallBorderless(button, GLYPH.CHART, UIManager.getColor("Spinner.buttonArrowColor"),
					IconFactory.disabledColor());
			return button;
		}

		public static JButton show(final Color color) {
			final JButton button = new JButton();
			makeSmallBorderless(button, GLYPH.EYE, color, IconFactory.disabledColor());
			return button;
		}

		public static JButton delete(final Color color) {
			final JButton button = new JButton();
			makeSmallBorderless(button, GLYPH.TRASH, color, IconFactory.disabledColor());
			return button;
		}

		public static JToggleButton edit() {
			final JToggleButton button = new JToggleButton();
			makeSmallBorderless(button, GLYPH.PEN, UIManager.getColor("Spinner.buttonArrowColor"),
					IconFactory.disabledColor());
			return button;
		}

		public static JButton options() {
			return new JButton(IconFactory.dropdownMenuIcon(GLYPH.OPTIONS, 1f, IconFactory.defaultColor()));
		}

		private static void makeSmallBorderless(final AbstractButton b, final IconFactory.GLYPH glyph, final Color color) {
			IconFactory.assignIcon(b, glyph, color, .8f);
			b.setFocusable(false);
			makeBorderless(b);
		}

		private static void makeSmallBorderless(final AbstractButton b,
												final IconFactory.GLYPH glyph,
												final Color defaultColor, final Color disabledColor) {
			IconFactory.assignIcon(b, glyph, defaultColor, disabledColor, .8f);
			b.setFocusable(false);
			makeBorderless(b);
		}

		public static void makeBorderless(final AbstractButton... buttons) {
			for (final AbstractButton button: buttons) {
				if (button != null) button.putClientProperty("JButton.buttonType", "borderless");
			}
		}

		public static JButton smallButton(final String text) {
			return smallButton(text, .85f, true);

		}

		public static JButton smallButton(final String text, final float scale, final boolean scaleInsets) {
			final JButton button = new JButton(text);
			final Font font = button.getFont();
			button.setFont(font.deriveFont(font.getSize() * scale));
			if (scaleInsets) {
				final Insets insets = button.getMargin();
				button.setMargin(new Insets((int) (insets.top * scale), (int) (insets.left *
						scale), (int) (insets.bottom * scale), (int) (insets.right * scale)));
			}
			return button;
		}

		public static void makeRoundRect(final AbstractButton button) {
			button.putClientProperty(FlatClientProperties.BUTTON_TYPE, FlatClientProperties.BUTTON_TYPE_ROUND_RECT);
		}

		public static JButton toolbarButton(final String badgeName) {
			final JButton button = new JButton(badgeName);
			button.putClientProperty(FlatClientProperties.BUTTON_TYPE, FlatClientProperties.BUTTON_TYPE_TOOLBAR_BUTTON);
			button.setFont(button.getFont().deriveFont(button.getFont().getSize2D()*.85f));
			return button;
		}

		public static JButton toolbarButton(final Action action, final String tooltipText) {
			final JButton button = new JButton(action);
			button.setText(null);
			final KeyStroke stroke = (KeyStroke) action.getValue(Action.ACCELERATOR_KEY);
			if (stroke == null) {
				button.setToolTipText(tooltipText);
			} else {
				final String modifiers = InputEvent.getModifiersExText(stroke.getModifiers());
				String key = KeyEvent.getKeyText(stroke.getKeyCode());
				if (!modifiers.isEmpty()) key = modifiers + "+" + key;
				button.setToolTipText("<HTML>"+ tooltipText + "<br>Or press " + key);
			}
			button.putClientProperty(FlatClientProperties.BUTTON_TYPE, FlatClientProperties.BUTTON_TYPE_TOOLBAR_BUTTON);
			return button;
		}

		public static JToggleButton toolbarToggleButton(final Action action, final String tooltipText,
														final IconFactory.GLYPH glyph1, final IconFactory.GLYPH glyph2) {
			return toolbarToggleButton(action, tooltipText, glyph1, glyph2, IconFactory.defaultColor());
		}

		public static JToggleButton toolbarToggleButton(final Action action, final String tooltipText,
														final IconFactory.GLYPH glyph1, final IconFactory.GLYPH glyph2, final Color color) {
			final JToggleButton button = new JToggleButton(action);
			IconFactory.assignIcon(button, glyph1, glyph2, color, 1f);
			button.setText(null);
			button.setToolTipText(tooltipText);
			button.putClientProperty(FlatClientProperties.BUTTON_TYPE, FlatClientProperties.BUTTON_TYPE_TOOLBAR_BUTTON);
			return button;
		}

		public static JButton toolbarButton(final IconFactory.GLYPH glyph, final Color color, final float scalingFactor) {
			final JButton button = toolbarButton("");
			IconFactory.assignIcon(button, glyph, color, scalingFactor);
			return button;
		}

		public static AbstractButton get(final Container parent, final String label) {
			final Stack<Component> stack = new Stack<>();
			stack.push(parent);
			while (!stack.isEmpty()) {
				final Component current = stack.pop();
				if (current instanceof AbstractButton && label.equals(((AbstractButton) current).getText())) {
					return (AbstractButton) current;
				}
				else if (current instanceof Container) {
					stack.addAll(Arrays.asList(((Container) current).getComponents()));
				}
			}
			return null;
		}

		/**
		 * Briefly "blinks" {@code button}'s icon a handful of times towards a color-inverted negative of itself/
		 * <p>
		 * The negative is derived from {@code button}'s own current icon (rasterized once into a {@link BufferedImage},
		 * RGB channels inverted pixel-by-pixel, alpha left untouched). Crossfades the two directly (same technique as
		 * {@code SplashScreen}'s icon transitions.
		 * </p>
		 * <p>
		 * Stops immediately, rather than running to completion, the moment {@code button} is actually clicked, and
		 * restores {@code button}'s original icon either way once done.
		 * </p>
		 *
		 * @param button          the button to be 'blinked'
		 * @param animationCycles the no. of animation cycles. Setting it to {@code -1} applies a default.
		 */
		public static void blink(final AbstractButton button, final int animationCycles) {
			final int ANIMATION_DURATION = 80000; // ms
			final int cycles = (animationCycles < 0) ? 60 : animationCycles; // # of pulses over the animation's run
			final Icon originalIcon = button.getIcon();
			if (originalIcon == null)
				return;
			final int w = originalIcon.getIconWidth();
			final int h = originalIcon.getIconHeight();
			if (w <= 0 || h <= 0)
				return;
			final BufferedImage snapshot = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
			final Graphics2D sg = snapshot.createGraphics();
			try {
				GuiUtils.setRenderingHints(sg);
				sg.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
				originalIcon.paintIcon(button, sg, 0, 0);
			} finally {
				sg.dispose();
			}
			// invert RGB in place, pixel by pixel; alpha (the icon's actual shape/antialiasing) is left untouched,
			// so only the "ink" color flips, not which pixels are painted at all
			for (int py = 0; py < h; py++) {
				for (int px = 0; px < w; px++) {
					final int argb = snapshot.getRGB(px, py);
					final int a = argb >>> 24;
					if (a == 0)
						continue; // fully transparent: nothing to invert
					final int r = 255 - ((argb >> 16) & 0xff);
					final int g = 255 - ((argb >> 8) & 0xff);
					final int b = 255 - (argb & 0xff);
					snapshot.setRGB(px, py, (a << 24) | (r << 16) | (g << 8) | b);
				}
			}
			final Icon negativeIcon = new ImageIcon(snapshot);
			// 0 == only originalIcon visible, 1 == only negativeIcon visible
			final float[] alpha = {0f};
			final Icon blendIcon = new Icon() {
				@Override
				public void paintIcon(final Component c, final Graphics g, final int x, final int y) {
					originalIcon.paintIcon(c, g, x, y);
					if (alpha[0] > 0f) {
						final Graphics2D g2 = (Graphics2D) g.create();
						try {
							g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, alpha[0]));
							negativeIcon.paintIcon(c, g2, x, y);
						} finally {
							g2.dispose();
						}
					}
				}

				@Override
				public int getIconWidth() {
					return originalIcon.getIconWidth();
				}

				@Override
				public int getIconHeight() {
					return originalIcon.getIconHeight();
				}
			};
			button.setIcon(blendIcon);
			final Animator animator = new Animator(ANIMATION_DURATION, new Animator.TimingTarget() {
				@Override
				public void timingEvent(final float fraction) {
					final float envelope = 1f - fraction; // linear decay: full strength -> nothing
					final float wave = (float) Math.abs(Math.sin(fraction * cycles * Math.PI));
					alpha[0] = envelope * wave;
					button.repaint();
				}

				@Override
				public void end() {
					button.setIcon(originalIcon);
				}
			});
			final ActionListener stopOnClick = new ActionListener() {
				@Override
				public void actionPerformed(final ActionEvent e) {
					if (animator.isRunning())
						animator.stop();
					// never leave blendIcon installed once the user has acted on the nudge
					button.setIcon(originalIcon);
					button.removeActionListener(this);
				}
			};
			button.addActionListener(stopOnClick);
			animator.start();
		}

		/** A two-row panel of small glyph buttons stacked one above the other. */
		public static class StackedButton extends JPanel {

			public final JButton topButton;
			public final JButton bottomButton;

			public StackedButton(final GLYPH top, final GLYPH bottom,
			                     final ActionListener topActionListener,
			                     final ActionListener bottomActionListener) {
				super(new GridLayout(2, 1, 0, 0));
				setOpaque(false);
				setBorder(new JButton().getBorder());
				setFocusable(false);
				topButton = makeHalfButton(top, topActionListener);
				bottomButton = makeHalfButton(bottom, bottomActionListener);
				add(topButton);
				add(bottomButton);
			}

			private static JButton makeHalfButton(final GLYPH glyph, final ActionListener listener) {
				final JButton btn = new JButton();
				IconFactory.assignIcon(btn, glyph, IconFactory.defaultColor(), IconFactory.disabledColor(), 1f);
				if (listener != null) btn.addActionListener(listener);
				btn.setMargin(new Insets(0, 0, 0, 0));
				makeBorderless(btn);
				btn.setFocusable(false);
				return btn;
			}

			@Override
			public void setToolTipText(final String text) {
				if (topButton != null) topButton.setToolTipText(text);
				if (bottomButton != null) bottomButton.setToolTipText(text);
			}

			@Override
			public void setEnabled(final boolean enabled) {
				super.setEnabled(enabled);
				if (topButton != null) topButton.setEnabled(enabled);
				if (bottomButton != null) bottomButton.setEnabled(enabled);
			}
		}

	}


	/** Utility methods for creating panels. */
	public static class Panels {

		private Panels() {
		}

		/**
		 * Creates a section with a header that collapses/expands its content when clicked.
		 * The parent window is re-packed on every toggle (see {@link CollapsiblePanel})
		 *
		 * @param title    the header text
		 * @param content  the component to show/hide
		 * @param expanded whether the section is initially expanded
		 * @return the section panel, to be added to a container
		 */
		public static CollapsiblePanel collapsibleSection(final String title, final JComponent content,
																	final boolean expanded) {
			return new CollapsiblePanel(title, content, !expanded);
		}

		/**
		 * Returns a "Boxed section" panel: its content enclosed by a thin, rounded outline in the theme's border color,
		 * with an optional title in the outline.
		 *
		 * @param title   the border title (none if null)
		 * @param content the contents of the panel
		 * @return the section panel
		 */
		public static JPanel section(final String title, final Component content) {
			final JPanel panel = new SectionPanel(title);
			panel.add(content, BorderLayout.CENTER);
			return panel;
		}

		/** Panel whose outline is rebuilt on LaF changes, so it always matches the theme's border color. */
		private static class SectionPanel extends JPanel {

			private static final long serialVersionUID = 1L;
			private final String title;
			private boolean ready; // updateUI() is called by the super constructor, before fields are set

			SectionPanel(final String title) {
				super(new BorderLayout());
				this.title = title;
				ready = true;
				updateBorder();
			}

			@Override
			public void updateUI() {
				super.updateUI();
				if (ready) updateBorder();
			}

			private void updateBorder() {
				final javax.swing.border.Border line = new FlatLineBorder(new Insets(4, 6, 4, 6),
						UIManager.getColor("Component.borderColor"), 1f, 8);
				setBorder((title == null) ? line : BorderFactory.createTitledBorder(line, title));
			}
		}

		/**
		 * Assembles a read-only HTML text panel that wraps to the width of its container.
		 * @param html the HTML contents
		 * @param initialWidth the initial pane width before it has been laid out
		 * @return the HTML text panel
		 */
		public static JEditorPane WrappingHtmlPane(final String html, final java.util.function.IntSupplier initialWidth) {
			return new WrappingHtmlPane(html, initialWidth);
		}

		private static class WrappingHtmlPane extends JEditorPane {
			private static final long serialVersionUID = 1L;
			private final transient java.util.function.IntSupplier initialWidth;

			WrappingHtmlPane(final String html, final java.util.function.IntSupplier initialWidth) {
				super("text/html", html);
				this.initialWidth = initialWidth;
				setEditable(false);
				setOpaque(false);
				setFocusable(false);
				putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, Boolean.TRUE); // use the font of the LAF
				// The height we reported was computed for an earlier width: once the real width is known, re-pack the
				// window if the text now needs a different height (otherwise empty space is left below the text)
				addComponentListener(new ComponentAdapter() {
					private int lastWidth = -1;

					@Override
					public void componentResized(final ComponentEvent e) {
						if (getWidth() == lastWidth) return;
						lastWidth = getWidth();
						SwingUtilities.invokeLater(() -> {
							final Window w = SwingUtilities.getWindowAncestor(WrappingHtmlPane.this);
							if (w == null || !isShowing()) return;
							if (Math.abs(getPreferredSize().height - getHeight()) > 2) {
								revalidate();
								w.pack();
							}
						});
					}
				});
			}

			@Override
			public Dimension getPreferredSize() {
				final Container parent = getParent();
				int w = initialWidth.getAsInt();
				if (parent != null && parent.getWidth() > 0) {
					// Width actually available: the parent's, minus its other children (e.g., the indent of a
					// CollapsiblePanel)
					w = parent.getWidth();
					for (final Component c : parent.getComponents())
						if (c != this) w -= c.getPreferredSize().width;
				}
				if (getWidth() != w) setSize(w, Short.MAX_VALUE);
				return new Dimension(w, super.getPreferredSize().height);
			}
		}
	}

	/** Utility methods for creating and styling {@link JScrollPane}s. */
	public static class ScrollPanes {

		private static JScrollPane create(final Component c) {
			final JScrollPane sp = new JScrollPane(c);
			sp.setWheelScrollingEnabled(true);
			return sp;
		}

		public static void setTopBottomBorder(final JScrollPane scrollPane) {
			scrollPane.setBorder(new FlatLineBorder(new Insets(1, 0, 1, 0),
					UIManager.getColor("Component.borderColor")));
		}

		public static void recolorTracks(final JScrollPane scrollPane, final Color color, final boolean updateUI) {
			Component corner = scrollPane.getCorner(JScrollPane.LOWER_TRAILING_CORNER);
			if (corner == null) {
				corner = new JPanel();
				scrollPane.setCorner(JScrollPane.LOWER_TRAILING_CORNER, corner);
			}
			corner.setBackground(color);
			final Map<String, Object> style = Map.of("track", color, "hoverTrackColor", color);
			scrollPane.getHorizontalScrollBar().putClientProperty(FlatClientProperties.STYLE, style);
			scrollPane.getVerticalScrollBar().putClientProperty(FlatClientProperties.STYLE, style);
			if (updateUI) scrollPane.updateUI();
		}
	}


	/** Utility methods for creating and styling {@link JSplitPane}s. */
	public static class SplitPanes {

		public static JSplitPane nonDraggableRightSplitPane() {
			// The divider is recreated whenever the UI is (re)installed (e.g., on LaF
			// changes), so the non-draggable/clickable behavior must be reapplied then
			final JSplitPane splitPane = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT) {
				@Override
				public void updateUI() {
					super.updateUI();
					SplitPanes.makeDividerClickable(this);
				}
			};
			splitPane.setOneTouchExpandable(true);
			splitPane.setResizeWeight(1.0); // give all extra space to the left side
			// FlatLaf customizations
			final String hoverColor = SNTColor.colorToString(Colors.selectionColor());
			final String pressedColor = SNTColor.colorToString(SNTColor.contrastHueColor(Colors.selectionColor()));

			splitPane.putClientProperty("JSplitPane.expandableSide", "left"); // collapse only to the left
			splitPane.putClientProperty(FlatClientProperties.STYLE,
					"style: plain;" + // either grip (default) or plain
							"border: null;" + // default should be already null
							"oneTouchButtonsPlacement: center;" + // flatlaf 3.8
							"arrowType: triangle;" + // chevron (default) or triangle
							"hoverColor: " + hoverColor + ";" +
							"pressedColor: " + pressedColor + ";" +
							"oneTouchPressedArrowColor: " + pressedColor + ";" +
							"oneTouchArrowColor: " + SNTColor.colorToString(IconFactory.defaultColor()) + ";" +
							"oneTouchHoverArrowColor: " + hoverColor + ";" +
							"oneTouchPressedArrowColor: " + pressedColor + ";");

			return splitPane;
		}

		/**
		 * Makes the divider of a split pane behave as a full-height toggle button:
		 * dragging is disabled and clicking anywhere on the divider triggers its
		 * one-touch (collapse/expand) button.
		 */
		static void makeDividerClickable(final JSplitPane splitPane) {
			if (!(splitPane.getUI() instanceof javax.swing.plaf.basic.BasicSplitPaneUI ui)) return;
			final javax.swing.plaf.basic.BasicSplitPaneDivider divider = ui.getDivider();
			// Disable dragging by removing only the motion listener. The press/release
			// listener is kept since LaF hover/pressed feedback may depend on it
			for (final java.awt.event.MouseMotionListener l : divider.getMouseMotionListeners()) {
				if (l.getClass().getEnclosingClass() == javax.swing.plaf.basic.BasicSplitPaneDivider.class)
					divider.removeMouseMotionListener(l);
			}
			applyDefaultCursor(splitPane, "hand");
			// One-touch buttons have their own cursor and are created lazily
			// (when setOneTouchExpandable(true) is called), so catch them as added
			divider.addContainerListener(new java.awt.event.ContainerAdapter() {
				@Override
				public void componentAdded(final java.awt.event.ContainerEvent e) {
					e.getChild().setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
				}
			});
			divider.addMouseListener(new java.awt.event.MouseAdapter() {
				@Override
				public void mouseReleased(final java.awt.event.MouseEvent e) {
					if (!javax.swing.SwingUtilities.isLeftMouseButton(e) || !divider.contains(e.getPoint()))
						return;
					// Same action as clicking the arrow: use the visible one-touch button
					for (final Component c : divider.getComponents()) {
						if (c instanceof javax.swing.AbstractButton b && b.isVisible() && b.isEnabled()) {
							b.doClick(0);
							return;
						}
					}
				}
			});
		}

		/**
		 * Sets the cursor of the divider (and its one-touch buttons): "hand", "move" or default
		 */
		public static void applyDefaultCursor(final JSplitPane splitPane, final String cursor) {
			if (cursor == null || !(splitPane.getUI() instanceof javax.swing.plaf.basic.BasicSplitPaneUI ui))
				return;
			final javax.swing.plaf.basic.BasicSplitPaneDivider divider = ui.getDivider();
			final int type = switch (cursor.toLowerCase()) {
				case "hand" -> java.awt.Cursor.HAND_CURSOR;
				case "move" -> java.awt.Cursor.MOVE_CURSOR;
				default -> java.awt.Cursor.DEFAULT_CURSOR;
			};
			final java.awt.Cursor c = java.awt.Cursor.getPredefinedCursor(type);
			divider.setCursor(c);
			for (final Component child : divider.getComponents())
				child.setCursor(c);
		}

	}

	/** Semantic UI colors (error/warning/link/selection/disabled) and a shared color chooser. */
	public static class Colors {

		private static final Color LINK_COLOR = new Color(0, 128, 255);
		private static final Color ERROR_COLOR = new Color(229, 62, 77); // #E53E4D
		private static final Color WARNING_COLOR = new Color(254, 210, 132); //#FED284
		private static final Color FALLBACK_SELECTION_COLOR = new Color(75, 110, 175);

		public static Color errorColor() {
			return ERROR_COLOR;
		}

		public static Color warningColor() {
			return WARNING_COLOR;
		}

		public static Color infoColor() {
			return LINK_COLOR;
		}

		public static Color disabledComponentColor() { // kept here for backwards compatibility
			return IconFactory.disabledColor();
		}

		public static Color selectionColor() {
			final Color c = UIManager.getColor("Tree.selectionBackground");
			return (c != null) ? c : FALLBACK_SELECTION_COLOR;
		}

		public static JColorChooser colorChooser(final Color defaultValue) {
			if (colorChooser == null) {
				colorChooser = new JColorChooser(defaultValue != null ? defaultValue : Color.WHITE);
				colorChooser.setPreviewPanel(new JPanel()); // remove preview pane
			}
			return colorChooser;
		}
	}

	/** Look-and-feel constants and methods for setting/restoring SNT's active {@link javax.swing.LookAndFeel}. */
	public static class LAF {

		public static final String LAF_LIGHT = FlatLightLaf.NAME;
		public static final String LAF_DEFAULT  = LAF_LIGHT;
		public static final String LAF_LIGHT_INTJ = FlatIntelliJLaf.NAME;
		public static final String LAF_DARK = FlatDarkLaf.NAME;
		public static final String LAF_DARCULA = FlatDarculaLaf.NAME;
		private static LookAndFeel existingLaf;

		public static String[] availableLookAndFeels() {
			return new String[] {LAF_LIGHT, LAF_LIGHT_INTJ, LAF_DARK, LAF_DARCULA};
		}

		public static void setLookAndFeel() {
			storeExistingLookAndFeel();
			// If SNT is not using FlatLaf but Fiji is, prefer Fiji choice
			if (existingLaf instanceof FlatLaf)
				return;
			// Otherwise apply SNT's L&F preference as long as it is valid
			final String lafName = SNTPrefs.getLookAndFeel(); // never null
			if (existingLaf == null || !lafName.equals(existingLaf.getName()))
				setLookAndFeel(SNTPrefs.getLookAndFeel(), false);
		}

		private static void storeExistingLookAndFeel() {
			existingLaf = UIManager.getLookAndFeel();
		}

		public static void restoreLookAndFeel() {
			try {
				if (existingLaf != null) UIManager.setLookAndFeel(existingLaf);
			} catch (final Error | Exception ignored) {
				// do nothing
			}
		}

		private static boolean setSystemLookAndFeel() {
			try {
				// With Ubuntu and java 8 we need to ensure we're using
				// GTK+ L&F otherwise no scaling occurs with hiDPI screens
				UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
				LookAndFeelFactory.installDefaultLookAndFeelAndExtension();
				LookAndFeelFactory.setProductsUsed(ProductNames.PRODUCT_COMMON);
				return true;
				// checkGTKLookAndFeel();
			} catch (final Error | Exception ignored) {
				return false;
			}
		}

		public static boolean setLookAndFeel(final String lookAndFeelName, final boolean persistentChoice) {
			return setLookAndFeel(lookAndFeelName, persistentChoice, (Component[])null);
		}

		public static boolean setLookAndFeel(final String lookAndFeelName, final boolean persistentChoice, final Component... componentsToUpdate) {
			boolean success;
			storeExistingLookAndFeel();
			switch (lookAndFeelName) {
				case (LAF_LIGHT):
					success = FlatLightLaf.setup();
					break;
				case (LAF_LIGHT_INTJ):
					success = FlatIntelliJLaf.setup();
					break;
				case (LAF_DARK):
					success = FlatDarkLaf.setup();
					break;
				case (LAF_DARCULA):
					success = FlatDarculaLaf.setup();
					break;
				default:
					success = setSystemLookAndFeel();
					if (!success) existingLaf = null;
					break;
			}
			if (!success) return false;
			if (componentsToUpdate == null) {
				FlatLaf.updateUI();
			} else {
				SwingUtilities.invokeLater(() -> {
					for (final Component component : componentsToUpdate) {
						if (component == null)
							continue;
						final Window window = (component instanceof Window) ? (Window) component
								: SwingUtilities.windowForComponent(component);
						try {
							SwingUtilities.updateComponentTreeUI(Objects.requireNonNullElse(window, component));
						} catch (final Exception ex) {
							SNTUtils.error("", ex);
						}
					}
				});
			}
			if (persistentChoice) {
				SNTPrefs.setLookAndFeel(lookAndFeelName);
			}
			return true;
		}
	}

	/** Utility methods for creating and reading {@link JSpinner}s and {@link JTextField}s. */
	public static class Fields {

		public static JSpinner integerSpinner(final int value, final int min,
											  final int max, final int step, final boolean allowEditing)
		{
			final int maxDigits = Integer.toString(max).length();
			final SpinnerModel model = new SpinnerNumberModel(value, min, max, step);
			final JSpinner spinner = new JSpinner(model);
			final JFormattedTextField textField = ((JSpinner.NumberEditor) spinner.getEditor()).getTextField();
			textField.setColumns(maxDigits);
			textField.setEditable(allowEditing);
			if (allowEditing) {
				// ((NumberFormatter) textField.getFormatter()).setAllowsInvalid(false); // This disables editing completely on Ubuntu!?
				final Color c = textField.getForeground();
				textField.addPropertyChangeListener(evt -> {
					if ("editValid".equals(evt.getPropertyName())) {
						textField.setForeground((Boolean.FALSE.equals(evt.getNewValue())) ? Colors.errorColor() : c);
					}
				});
			}
			return spinner;
		}

		public static JSpinner doubleSpinner(final double value, final double min,
												 final double max, final double step, final int nDecimals)
		{
			return doubleSpinner(value, min, max, step, nDecimals, false);
		}

		/**
		 * Same as {@link #doubleSpinner(double, double, double, double, int)}, optionally with
		 * proportional steps: each arrow click changes the value by the larger of {@code step} and
		 * 10% of the current value (clamped to the range), which keeps wide ranges navigable
		 */
		public static JSpinner doubleSpinner(final double value, final double min,
												 final double max, final double step, final int nDecimals,
												 final boolean proportionalSteps)
		{
			final int maxDigits = SNTUtils.formatDouble(max, nDecimals).length();
			final SpinnerNumberModel model = (proportionalSteps)
					? new SpinnerNumberModel(value, min, max, step) {
						private static final long serialVersionUID = 1L;
						private double delta(final double v) {
							return Math.max(getStepSize().doubleValue(), 0.1 * Math.abs(v));
						}
						@Override
						public Object getNextValue() {
							final double v = getNumber().doubleValue();
							final double mx = ((Number) getMaximum()).doubleValue();
							return (v >= mx) ? null : Math.min(mx, v + delta(v));
						}
						@Override
						public Object getPreviousValue() {
							final double v = getNumber().doubleValue();
							final double mn = ((Number) getMinimum()).doubleValue();
							return (v <= mn) ? null : Math.max(mn, v - delta(v));
						}
					}
					: new SpinnerNumberModel(value, min, max, step);
			final JSpinner spinner = new JSpinner(model);
			final JFormattedTextField textfield = ((DefaultEditor) spinner.getEditor())
					.getTextField();
			textfield.setColumns(maxDigits);
			final NumberFormatter formatter = (NumberFormatter) textfield
					.getFormatter();
			final StringBuilder decString = new StringBuilder();
			while (decString.length() < nDecimals)
				decString.append("0");
			final DecimalFormat decimalFormat = new DecimalFormat("0." + decString);
			formatter.setFormat(decimalFormat);
			formatter.setAllowsInvalid(false);
			return spinner;
		}

		/**
		 * Pairs {@code spinner} with a borderless "reset to default" button (undo glyph). Pressing it sets the spinner
		 * to {@code defaultValue}, so any {@link javax.swing.event.ChangeListener} registered on the spinner fires as
		 * if the user had typed the value. The caller keeps using {@code spinner} itself for listeners/values and only
		 * adds the returned panel to its layout. The button is enabled only while the spinner is.
		 *
		 * @param spinner      the spinner (its model must be a {@link SpinnerNumberModel} or accept {@code defaultValue})
		 * @param defaultValue the value restored by the button. It should match the model's number type
		 * @return a panel holding the spinner and the reset button
		 */
		public static JPanel withDefaultButton(final JSpinner spinner, final Number defaultValue) {
			final double d = defaultValue.doubleValue();
			final String valueString = (d == Math.rint(d)) ? String.valueOf((long) d) : SNTUtils.formatDouble(d, 2);
			final JButton reset = Buttons.undo("Reset to default (" + valueString + ")");
			reset.addActionListener(e -> spinner.setValue(defaultValue));
			reset.setEnabled(spinner.isEnabled());
			spinner.addPropertyChangeListener("enabled", evt -> reset.setEnabled(spinner.isEnabled()));
			final JPanel panel = new JPanel(new BorderLayout(2, 0));
			panel.setOpaque(false);
			panel.add(spinner, BorderLayout.CENTER);
			panel.add(reset, BorderLayout.EAST);
			return panel;
		}

		public static double extractDouble(final JTextField textfield) {
			try {
				final NumberFormat nf = NumberFormat.getInstance(Locale.US);
				final Number number = nf.parse(textfield.getText().trim());
				return number.doubleValue();
			}
			catch (final NullPointerException | ParseException ignored) {
				return Double.NaN; // invalid user input
			}
		}

		public static void addClearButton(final JTextField textField) {
			textField.putClientProperty(FlatClientProperties.TEXT_FIELD_SHOW_CLEAR_BUTTON, true);
		}

		public static void addPlaceholder(final JTextField textField, final String placeholder) {
			textField.putClientProperty(FlatClientProperties.PLACEHOLDER_TEXT, placeholder);
		}
	}

	/** Utility methods for wrapping, truncating, escaping, and lightly formatting plain/HTML text. */
	public static class Text {

		// Shared, Component-free metrics context reused by renderedWidth() and MenuItems#defaultHeight():
		private static final FontRenderContext RENDER_CONTEXT = new FontRenderContext(null, true, true);

		private static String wrapHtml(final String escapedText) {
			return "<HTML><div width=" + Buttons.NOTICE_MAX_WIDTH + ">" + escapedText + "</div>";
		}

		/**
		 * Truncates plain text to fit within {@code maxWidth} pixels (appending an ellipsis), measuring width via
		 * {@link Text#renderedWidth}. Backs off to the previous word boundary, if any, so the ellipsis doesn't
		 * follow half a word. Returns {@code text} unchanged if it already fits.
		 */
		private static String truncateToWidth(final String text, final int maxWidth) {
			if (renderedWidth(text) <= maxWidth) return text;
			final String ellipsis = "...";
			int lo = 0, hi = text.length();
			while (lo < hi) {
				final int mid = (lo + hi + 1) / 2;
				if (renderedWidth(text.substring(0, mid) + ellipsis) <= maxWidth) lo = mid; else hi = mid - 1;
			}
			final int lastSpace = text.lastIndexOf(' ', lo - 1);
			if (lastSpace > 0) lo = lastSpace;
			return text.substring(0, lo).stripTrailing() + ellipsis;
		}

		/**
		 * Converts an action-name string to Title Case.
		 */
		public static String toTitleCase(final String s) {
			if (s == null || s.isEmpty()) return s;
			final String[] words = s.replaceAll("[-_]", " ").split("\\s+");
			final StringBuilder sb = new StringBuilder();
			for (final String w : words) {
				if (!w.isEmpty()) {
					if (!sb.isEmpty()) sb.append(' ');
					if ("snt".equalsIgnoreCase(w))
						sb.append("SNT");
					else {
						sb.append(Character.toUpperCase(w.charAt(0)));
						if (w.length() > 1) sb.append(w.substring(1));
					}
				}
			}
			return sb.toString();
		}

		public static int renderedWidth(final String text) {
			Font font = UIManager.getFont("Label.font");
			if (font == null) font = new JLabel().getFont();
			return (int) Math.ceil(font.getStringBounds(text, RENDER_CONTEXT).getWidth());
		}

		/**
		 * Escapes the handful of characters that are meaningful to an HTML parser. Use before placing plain text
		 * inside HTML markup, so that a stray '&lt;'/'&amp;' in it is displayed literally instead of being misread as
		 * markup (an unescaped '&lt;'  in particular would otherwise be parsed as the start of a tag and swallow the rest
		 * of the text)
		 *
		 * @param text the plain text to escape
		 */
		public static String escapeHtml(final String text) {
			return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
		}

		/**
		 * Lists up to three names, e.g., "a.swc, b.swc, c.swc and 2 more".
		 *
		 * @param names the names. They are HTML-escaped
		 */
		public static String summarize(final java.util.List<String> names) {
			return names.stream().limit(3).map(Text::escapeHtml).collect(java.util.stream.Collectors.joining(", "))
					+ ((names.size() > 3) ? " and " + (names.size() - 3) + " more" : "");
		}

		/**
		 * Joins lines in a fixed-width HTML block suitable for dialogs. Dialogs treat text starting with
		 * {@code <html>} as markup, so plain line breaks would otherwise be lost.
		 *
		 * @param lines the lines. Any user-provided text in them must be escaped by the caller, see
		 *              {@link #escapeHtml(String)}
		 */
		public static String htmlLines(final String... lines) {
			return "<html><body><div style='width:400px;'>" + String.join("<br>", lines);
		}

		/**
		 * Converts a minimal, deliberately limited subset of Markdown (bold: {@code **text**} or
		 * {@code __text__}; italic: {@code *text*} or {@code _text_}) into HTML. The input is
		 * first run through {@link Text#escapeHtml(String)}, so a literal '&lt;', '&gt;', or '&amp;' in {@code text}
		 * is preserved as-is rather than read as markup, and only the recognized emphasis markers are turned
		 * into {@code <b>}/{@code <i>} tags; everything else is left as plain (now HTML-safe) text.
		 *
		 * @param text the plain text, optionally containing basic Markdown emphasis markers
		 * @return HTML-escaped text with recognized Markdown emphasis converted to {@code <b>}/{@code <i>} tags
		 */
		public static String markdownToHtml(final String text) {
			String html = escapeHtml(text);
			html = MarkdownPatterns.BOLD_STAR.matcher(html).replaceAll("<b>$1</b>");
			html = MarkdownPatterns.BOLD_UNDERSCORE.matcher(html).replaceAll("<b>$1</b>");
			html = MarkdownPatterns.ITALIC_STAR.matcher(html).replaceAll("<i>$1</i>");
			html = MarkdownPatterns.ITALIC_UNDERSCORE.matcher(html).replaceAll("<i>$1</i>");
			return html;
		}

		public static String truncate(final String label, final int maxLength) {
			if (label != null && label.length() > maxLength) {
				return label.substring(0, maxLength-2) + "...";
			}
			return label;
		}

		public static boolean containsNumber(final String text) {
			if (text == null) return false;
			final int len = text.length();
			int i = 0;
			while (i < len) {
				if (!Character.isDigit(text.charAt(i))) {
					i++;
					continue;
				}
				final int start = i;
				while (i < len && Character.isDigit(text.charAt(i))) i++;
				// run is [start, i); exclude only if trapped by letters on both sides
				final boolean leftLetter = start > 0 && Character.isLetter(text.charAt(start - 1));
				final boolean rightLetter = i < len && Character.isLetter(text.charAt(i));
				if (!(leftLetter && rightLetter)) return true;
			}
			return false;
		}

		public static boolean containsSeparator(final String text) {
			if (text == null) return false;
			return text.contains(",") || text.contains(" ") || text.contains("\t") || text.contains(";")
					|| text.contains("|") || text.contains("\n");
		}

		/** Copies text to the system clipboard */
		public static void copyToClipboard(final String text) {
			Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
		}

		public static String getClipboard() {
			try {
				final Clipboard clipboard = Toolkit.getDefaultToolkit().getSystemClipboard();
				final Transferable transferable = clipboard.getContents(null);
				if (transferable != null && transferable.isDataFlavorSupported(DataFlavor.stringFlavor))
					return (String) transferable.getTransferData(DataFlavor.stringFlavor);
			} catch (final IOException | UnsupportedFlavorException e) {
				return null;
			}
			return null;
		}

	}

	/** A process-wide, persistent queue of pending notices for a notification-center UI element. */
	public static class Notices {

		/**
		 * Queues a notification for the (single, process-wide) notification-center UI element (see
		 * {@link #setNotificationsListener}). Does not display anything itself (see {@link #notify(String, int)} for that)
		 *
		 * @param html   the notification's HTML-formatted message
		 * @param url    an optional URL to be opened if the message is clicked, or null
		 * @param action an optional in-app action to be run if the message is clicked, or null
		 * @return the queued notice, e.g., to {@link #dismissPendingNotice(PendingNotice) withdraw} it once it is no
		 *         longer relevant (notices carry no expiry)
		 */
		public static PendingNotice queueNotice(final String html, final String url, final Runnable action) {
			return queueNotice(html, url, action, LogLevel.INFO);
		}

		/**
		 * As {@link #queueNotice(String, String, Runnable)}, but also specifying the notice's severity
		 *
		 * @param logLevel the notice's severity as defined by {@link LogLevel}, used to pick an accent icon for it
		 */
		public static PendingNotice queueNotice(final String html, final String url, final Runnable action,
									   final int logLevel) {
			while (pendingNotices.size() >= MAX_PENDING_NOTICES) {
				try {
					pendingNotices.removeFirst();
				} catch (final IndexOutOfBoundsException ignored) {
					break; // another thread already drained it
				}
			}
			final PendingNotice notice = new PendingNotice(html, url, action, logLevel);
			pendingNotices.add(notice);
			fireNotificationsChanged();
			return notice;
		}

		/**
		 * Removes a single notice from the queue, e.g., once the user has seen/acted on it. Other queued notices
		 * are left untouched.
		 *
		 * @param notice the notice to remove, typically one previously returned by {@link #getPendingNotices()}
		 */
		public static void dismissPendingNotice(final PendingNotice notice) {
			if (pendingNotices.remove(notice)) fireNotificationsChanged();
		}

		/**
		 * Empties the notification queue, e.g., once the user has seen/acknowledged all of its contents.
		 */
		public static void clearPendingNotices() {
			pendingNotices.clear();
			fireNotificationsChanged();
		}

		/**
		 * Registers the listener invoked (on the EDT) whenever the pending-notifications queue changes (an entry is
		 * added or removed). Intended for driving a UI element, such as a status bar button, that needs to reflect
		 * {@link #hasPendingNotices()} accurately. There is only one queue process-wide, so registering a new
		 * listener replaces whichever one was previously set
		 *
		 * @param listener the listener to be run on change, or null to unregister
		 */
		public static void setNotificationsListener(final Runnable listener) {
			notificationsListener = listener;
		}

		private static void fireNotificationsChanged() {
			if (notificationsListener != null) SwingUtilities.invokeLater(notificationsListener);
		}

		/**
		 * @return an unmodifiable snapshot of the notifications currently queued
		 */
		public static List<PendingNotice> getPendingNotices() {
			return List.copyOf(pendingNotices);
		}

		/**
		 * @return true if one or more notifications are queued
		 */
		public static boolean hasPendingNotices() {
			return !pendingNotices.isEmpty();
		}

		/**
		 * A notification message queued for a persistent notification-center UI element. Unlike a transient popup
		 * (see {@link #showNotification}, an entry here is only removed by an explicit
		 * {@link Notices#dismissPendingNotice(PendingNotice)} (or {@link Notices#clearPendingNotices()}), so it survives indefinitely
		 * until the user actually acts on it
		 *
		 * @param html     the notification's HTML-formatted message
		 * @param url      an optional URL to be opened if the message is clicked, or null
		 * @param action   an optional in-app action to be run if the message is clicked, or null. Unlike {@code url}
		 *                 (a link to somewhere outside the application)
		 * @param logLevel the notice's severity as defined by {@link LogLevel}, used to pick an accent icon for it.
		 */
		public record PendingNotice(String html, String url, Runnable action, int logLevel) {

			public final static int INFO = LogLevel.INFO;
			public final static int WARN = LogLevel.WARN;
			public final static int ERROR = LogLevel.ERROR;

			public PendingNotice(final String html, final String url, final Runnable action) {
				this(html, url, action, LogLevel.INFO);
			}
		}
	}
}
