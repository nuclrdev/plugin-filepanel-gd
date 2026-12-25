package dev.nuclr.plugin.core.panel.gdrive.ui;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;

import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.KeyStroke;
import javax.swing.UIManager;

/** The plugin's dialog pieces; every dialog closes on Escape, like all of Commander's. */
public final class Dialogs {

	private static final int TEXT_WIDTH = 420;

	private Dialogs() {
	}

	public static void closeOnEscape(JDialog dialog, Runnable onEscape) {
		var root = dialog.getRootPane();
		root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
				"nuclr.dialog.close");
		root.getActionMap().put("nuclr.dialog.close", new AbstractAction() {
			private static final long serialVersionUID = 1L;

			@Override
			public void actionPerformed(ActionEvent event) {
				onEscape.run();
			}
		});
	}

	/** Yes/No, No by default; Escape answers No. */
	public static boolean confirm(Component parent, String title, String message) {
		var pane = new JOptionPane(message, JOptionPane.QUESTION_MESSAGE, JOptionPane.YES_NO_OPTION);
		pane.setInitialValue(JOptionPane.NO_OPTION);
		var dialog = pane.createDialog(parent, title);
		dialog.setVisible(true);
		dialog.dispose();
		return Integer.valueOf(JOptionPane.YES_OPTION).equals(pane.getValue());
	}

	public static void error(Component parent, String title, String message) {
		JOptionPane.showMessageDialog(parent, wrapped(message), title, JOptionPane.ERROR_MESSAGE);
	}

	public static void info(Component parent, String title, String message) {
		JOptionPane.showMessageDialog(parent, wrapped(message), title, JOptionPane.INFORMATION_MESSAGE);
	}

	/** One line of text; {@code null} when the user backed out or left it empty. */
	public static String prompt(Component parent, String title, String message, String initial) {
		Object answer = JOptionPane.showInputDialog(parent, message, title, JOptionPane.PLAIN_MESSAGE, null, null,
				initial == null ? "" : initial);
		String text = answer == null ? null : answer.toString().strip();
		return text == null || text.isEmpty() ? null : text;
	}

	/** The window to put a dialog over: the one the user is in. */
	public static java.awt.Window active() {
		return java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow();
	}

	/** Run on the event thread: now when already there, otherwise as soon as it is free. */
	public static void onEdt(Runnable work) {
		if (javax.swing.SwingUtilities.isEventDispatchThread()) {
			work.run();
		} else {
			javax.swing.SwingUtilities.invokeLater(work);
		}
	}

	/**
	 * Lines that may be many (what a copy could not do), under a sentence that sums them up.
	 * Closes on Escape.
	 */
	public static void list(Component parent, String title, String summary, java.util.List<String> lines) {
		var area = new javax.swing.JTextArea(String.join("\n", lines), Math.min(12, Math.max(3, lines.size())), 48);
		area.setEditable(false);
		area.setLineWrap(true);
		area.setWrapStyleWord(true);
		var panel = new JPanel(new BorderLayout(0, 8));
		panel.add(text(summary), BorderLayout.NORTH);
		panel.add(new javax.swing.JScrollPane(area), BorderLayout.CENTER);
		JOptionPane.showMessageDialog(parent, panel, title, JOptionPane.WARNING_MESSAGE);
	}

	// ------------------------------------------------------------------ layout

	public static JPanel form() {
		var form = new JPanel(new GridBagLayout());
		form.setBorder(BorderFactory.createEmptyBorder(14, 14, 6, 14));
		return form;
	}

	public static GridBagConstraints at() {
		var at = new GridBagConstraints();
		at.insets = new Insets(4, 4, 4, 4);
		at.anchor = GridBagConstraints.WEST;
		at.gridx = 0;
		at.gridy = 0;
		at.weightx = 1;
		return at;
	}

	/** Plain text that wraps at the dialog's width. */
	public static JLabel text(String plain) {
		return new JLabel(wrapped(plain));
	}

	public static JLabel note(String plain, Color color) {
		var label = text(plain);
		if (color != null) {
			label.setForeground(color);
		}
		return label;
	}

	public static Color warning() {
		Color c = UIManager.getColor("Component.warning.focusedBorderColor");
		return c != null ? c : new Color(0xE8A200);
	}

	public static Color muted() {
		Color c = UIManager.getColor("Label.disabledForeground");
		return c != null ? c : Color.GRAY;
	}

	public static String wrapped(String plain) {
		return "<html><div style='width:" + TEXT_WIDTH + "px'>" + escape(plain == null ? "" : plain) + "</div></html>";
	}

	public static String escape(String text) {
		return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\n", "<br>");
	}

	/** Replace what the dialog shows with {@code form} and a row of buttons. */
	public static void lay(JDialog dialog, JComponent form, JButton... buttons) {
		var content = dialog.getContentPane();
		content.removeAll();
		var bar = new JPanel(new FlowLayout(FlowLayout.RIGHT));
		for (var button : buttons) {
			bar.add(button);
		}
		content.add(form, BorderLayout.CENTER);
		content.add(bar, BorderLayout.SOUTH);
		dialog.getRootPane().setDefaultButton(null);
		dialog.pack();
		var size = dialog.getSize();
		dialog.setSize(new Dimension(Math.max(size.width, 500), size.height));
		dialog.revalidate();
		dialog.repaint();
	}
}
