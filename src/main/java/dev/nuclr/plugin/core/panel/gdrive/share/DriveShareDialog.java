package dev.nuclr.plugin.core.panel.gdrive.share;

import static dev.nuclr.plugin.core.panel.gdrive.Messages.tr;

import java.awt.Component;
import java.awt.Dialog;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.swing.BorderFactory;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JRadioButton;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;

import dev.nuclr.plugin.core.panel.gdrive.Drive;
import dev.nuclr.plugin.core.panel.gdrive.Errors;
import dev.nuclr.plugin.core.panel.gdrive.auth.Account;
import dev.nuclr.plugin.core.panel.gdrive.auth.OAuthClient;
import dev.nuclr.plugin.core.panel.gdrive.share.DriveShare.Access;
import dev.nuclr.plugin.core.panel.gdrive.share.DriveShare.Item;
import dev.nuclr.plugin.core.panel.gdrive.share.DriveShare.Result;
import dev.nuclr.plugin.core.panel.gdrive.share.DriveShare.Run;
import dev.nuclr.plugin.core.panel.gdrive.share.DriveShare.State;
import dev.nuclr.plugin.core.panel.gdrive.ui.ConnectDialog;
import dev.nuclr.plugin.core.panel.gdrive.ui.Dialogs;
import lombok.extern.slf4j.Slf4j;

/**
 * Sharing files through Google Drive, in one dialog that moves through its steps: choose the
 * account, the folder and who gets access; upload; then one line per file saying how it ended,
 * with the working links already on the clipboard.
 *
 * <p>Cancel during the upload stops the remaining work and keeps what was finished; the result
 * step then offers to take it back. Escape or closing the window stops the work as well.
 */
@Slf4j
public final class DriveShareDialog {

	/** Narrower than the list, so a reason wraps under its file and not behind the state column. */
	private static final int DETAIL_WIDTH = 330;

	private final JDialog dialog;
	private final List<Item> items;
	private final Drive.Services services;
	private final AtomicBoolean cancelled = new AtomicBoolean();
	private volatile boolean closed;
	private Run run;

	private DriveShareDialog(Component owner, List<Item> items, Drive.Services services) {
		this.items = List.copyOf(items);
		this.services = services;
		this.dialog = new JDialog(owner == null ? null : SwingUtilities.getWindowAncestor(owner), tr("share.title"),
				Dialog.ModalityType.MODELESS);
		dialog.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
		Dialogs.closeOnEscape(dialog, dialog::dispose);
		dialog.addWindowListener(new WindowAdapter() {
			@Override
			public void windowClosed(WindowEvent event) {
				closed = true;
				cancelled.set(true);
			}
		});
	}

	/**
	 * Open the dialog on its first step. Call on the event thread.
	 *
	 * @return the dialog, for tests and screenshots
	 */
	public static JDialog show(Component owner, List<Item> items, Drive.Services services) {
		var share = new DriveShareDialog(owner, items, services);
		share.setup(null);
		share.dialog.setLocationRelativeTo(owner);
		share.dialog.setVisible(true);
		return share.dialog;
	}

	// ------------------------------------------------------------------ step 1: what and for whom

	private void setup(Account preferred) {
		var accounts = services.accounts().list();
		var form = Dialogs.form();
		var at = Dialogs.at();
		at.gridwidth = 2;

		long total = 0;
		for (var item : items) {
			total = total < 0 || item.size() < 0 ? -1 : total + item.size();
		}
		form.add(Dialogs.text(total < 0 ? tr("share.summary.count", items.size())
				: tr("share.summary", items.size(), Errors.size(total))), at);
		at.gridy++;

		if (accounts.isEmpty()) {
			// No account yet: say what signing in means, then offer it right here.
			// With Nuclr's client the sign-in is the narrow one; with an own client the next dialog says what it sees.
			form.add(Dialogs.text(OAuthClient.builtIn().usable() ? tr("share.no.account.limited") : tr("share.no.account")),
					at);
			var signIn = new JButton(tr("connect.signin"));
			signIn.addActionListener(e -> ConnectDialog.show(dialog, services, false).ifPresent(this::setup));
			Dialogs.lay(dialog, form, signIn, cancelButton());
			dialog.getRootPane().setDefaultButton(signIn);
			return;
		}

		var account = new JComboBox<String>();
		for (var each : accounts) {
			account.addItem(each.email());
		}
		if (preferred != null) {
			account.setSelectedItem(preferred.email());
		}
		var another = new JButton(tr("share.account.add"));
		another.addActionListener(e -> ConnectDialog.show(dialog, services, false).ifPresent(this::setup));
		var folder = new JTextField(DriveShare.folderPath(Instant.now()), 30);

		var anyone = new JRadioButton(tr("share.access.anyone"), true);
		var people = new JRadioButton(tr("share.access.people"));
		var group = new ButtonGroup();
		group.add(anyone);
		group.add(people);
		var emails = new JTextField(30);
		emails.putClientProperty("JTextField.placeholderText", tr("share.emails.hint"));
		var notify = new JCheckBox(tr("share.notify"), true);
		var message = new JTextField(30);
		message.putClientProperty("JTextField.placeholderText", tr("share.message.hint"));
		var problem = Dialogs.note(" ", Dialogs.warning());
		Runnable modes = () -> {
			emails.setEnabled(people.isSelected());
			notify.setEnabled(people.isSelected());
			message.setEnabled(people.isSelected() && notify.isSelected());
		};
		anyone.addActionListener(e -> modes.run());
		people.addActionListener(e -> modes.run());
		notify.addActionListener(e -> modes.run());
		modes.run();

		var fields = new JPanel(new GridBagLayout());
		var f = Dialogs.at();
		f.insets = new Insets(3, 0, 3, 8);
		f.weightx = 0;
		row(fields, f, new JLabel(tr("share.account")), account, another);
		row(fields, f, new JLabel(tr("share.folder")), folder, null);
		at.fill = GridBagConstraints.HORIZONTAL;
		form.add(fields, at);
		at.gridy++;
		at.fill = GridBagConstraints.NONE;

		form.add(anyone, at);
		at.gridy++;
		form.add(Dialogs.note(tr("share.access.anyone.hint"), Dialogs.muted()), at);
		at.gridy++;
		form.add(people, at);
		at.gridy++;
		var who = new JPanel(new GridBagLayout());
		var w = Dialogs.at();
		w.insets = new Insets(3, 20, 3, 8);
		w.fill = GridBagConstraints.HORIZONTAL;
		who.add(emails, w);
		w.gridy++;
		who.add(notify, w);
		w.gridy++;
		who.add(message, w);
		at.fill = GridBagConstraints.HORIZONTAL;
		form.add(who, at);
		at.gridy++;
		at.fill = GridBagConstraints.NONE;
		form.add(problem, at);

		var share = new JButton(tr("share.button"));
		share.addActionListener(e -> {
			var to = addresses(emails.getText());
			if (people.isSelected() && to.isEmpty()) {
				problem.setText(Dialogs.wrapped(tr("share.emails.missing")));
				return;
			}
			var chosen = accounts.get(Math.max(0, account.getSelectedIndex()));
			var access = anyone.isSelected() ? Access.anyoneWithLink()
					: new Access(false, to, notify.isSelected(), message.getText());
			start(chosen, folder.getText(), access);
		});
		Dialogs.lay(dialog, form, share, cancelButton());
		dialog.getRootPane().setDefaultButton(share);
		share.requestFocusInWindow();
	}

	private static void row(JPanel panel, GridBagConstraints at, JLabel label, Component field, Component extra) {
		at.gridx = 0;
		at.weightx = 0;
		at.fill = GridBagConstraints.NONE;
		panel.add(label, at);
		at.gridx = 1;
		at.weightx = 1;
		at.fill = GridBagConstraints.HORIZONTAL;
		panel.add(field, at);
		if (extra != null) {
			at.gridx = 2;
			at.weightx = 0;
			at.fill = GridBagConstraints.NONE;
			panel.add(extra, at);
		}
		at.gridy++;
	}

	/** The addresses in what the user typed: separated by commas, semicolons or spaces. */
	static List<String> addresses(String typed) {
		var out = new ArrayList<String>();
		for (String part : (typed == null ? "" : typed).split("[,;\\s]+")) {
			if (part.indexOf('@') > 0 && part.indexOf('@') < part.length() - 1 && !out.contains(part)) {
				out.add(part);
			}
		}
		return out;
	}

	// ------------------------------------------------------------------ step 2: upload

	/** What the upload step shows; updated from the worker through the event thread. */
	private final class Meter implements DriveShare.Listener {
		private final JLabel label = Dialogs.text(tr("share.preparing"));
		private final JProgressBar bar = new JProgressBar(0, 1000);

		Meter() {
			bar.setIndeterminate(true);
		}

		@Override
		public void file(int index, String name) {
			SwingUtilities.invokeLater(() -> label.setText(Dialogs.wrapped(tr("share.uploading", index + 1, items.size(), name))));
		}

		@Override
		public void bytes(long done, long total) {
			SwingUtilities.invokeLater(() -> {
				bar.setIndeterminate(total <= 0);
				if (total > 0) {
					bar.setValue((int) Math.min(1000, done * 1000 / total));
				}
			});
		}
	}

	private Meter uploading() {
		var meter = new Meter();
		var form = Dialogs.form();
		var at = Dialogs.at();
		form.add(meter.label, at);
		at.gridy++;
		at.fill = GridBagConstraints.HORIZONTAL;
		form.add(meter.bar, at);
		var stop = new JButton(tr("common.cancel"));
		stop.addActionListener(e -> {
			// Stop after the file in hand; the result step shows what made it.
			cancelled.set(true);
			stop.setEnabled(false);
		});
		Dialogs.lay(dialog, form, stop);
		return meter;
	}

	private void start(Account account, String folder, Access access) {
		var meter = uploading();
		cancelled.set(false);
		background(() -> {
			var finished = DriveShare.share(services.api(account), folder, items, access, meter, cancelled::get);
			SwingUtilities.invokeLater(() -> results(finished));
		});
	}

	private void again(Access access) {
		var meter = uploading();
		cancelled.set(false);
		var held = run;
		background(() -> {
			if (access == null) {
				DriveShare.retry(held, meter, cancelled::get);
			} else {
				DriveShare.retry(held, access, meter, cancelled::get);
			}
			SwingUtilities.invokeLater(() -> results(held));
		});
	}

	// ------------------------------------------------------------------ step 3: how it ended

	private void results(Run finished) {
		if (closed) {
			return;
		}
		run = finished;
		var all = finished.results();
		long shared = finished.shared();
		String links = finished.text();
		if (!links.isEmpty()) {
			copy(links);
		}

		var form = Dialogs.form();
		var at = Dialogs.at();
		// Never "Shared" when anything is not: say how many.
		form.add(Dialogs.text(finished.allShared() ? tr("share.result.all", shared)
				: tr("share.result.some", shared, all.size())), at);
		at.gridy++;

		var list = new FitWidth();
		list.setBorder(BorderFactory.createEmptyBorder(4, 6, 4, 6));
		var l = Dialogs.at();
		l.insets = new Insets(2, 0, 2, 12);
		for (var result : all) {
			l.gridx = 0;
			l.weightx = 1;
			list.add(new JLabel(result.name()), l);
			l.gridx = 1;
			l.weightx = 0;
			var state = new JLabel(state(result));
			state.setForeground(result.state() == State.SHARED ? state.getForeground() : Dialogs.warning());
			list.add(state, l);
			l.gridy++;
			var detail = new ArrayList<String>();
			if (result.state() != State.SHARED && result.reason() != null) {
				detail.add(result.reason());
			} else {
				detail.addAll(result.refused());
			}
			for (String line : detail) {
				l.gridx = 0;
				l.gridwidth = 2;
				var note = new JLabel("<html><div style='width:" + DETAIL_WIDTH + "px'>" + Dialogs.escape(line)
						+ "</div></html>");
				note.setForeground(Dialogs.muted());
				list.add(note, l);
				l.gridwidth = 1;
				l.gridy++;
			}
		}
		// Rows start at the top, whatever the height.
		l.gridx = 0;
		l.weighty = 1;
		list.add(new JLabel(), l);
		at.fill = GridBagConstraints.HORIZONTAL;
		var scroll = new JScrollPane(list, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
				JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
		scroll.setPreferredSize(new java.awt.Dimension(480, Math.max(70, Math.min(260, list.getPreferredSize().height + 6))));
		form.add(scroll, at);
		at.gridy++;
		at.fill = GridBagConstraints.NONE;
		if (!links.isEmpty()) {
			form.add(Dialogs.note(finished.access().anyone() ? tr("share.result.copied.anyone") : tr("share.result.copied"),
					Dialogs.muted()), at);
		}

		var buttons = new ArrayList<JButton>();
		if (!links.isEmpty()) {
			var copy = new JButton(tr("share.copy"));
			copy.addActionListener(e -> copy(links));
			buttons.add(copy);
		}
		if (!finished.allShared()) {
			if (finished.publicBlocked()) {
				// Public links are refused for every file here: sharing with named people may still work.
				var people = new JButton(tr("share.retry.people"));
				people.addActionListener(e -> askPeople());
				buttons.add(people);
			}
			var retry = new JButton(tr("share.retry"));
			retry.addActionListener(e -> again(null));
			buttons.add(retry);
			if (finished.anythingUploaded()) {
				var remove = new JButton(tr("share.remove"));
				remove.addActionListener(e -> remove());
				buttons.add(remove);
			}
		}
		var close = closeButton();
		buttons.add(close);
		Dialogs.lay(dialog, form, buttons.toArray(JButton[]::new));
		dialog.getRootPane().setDefaultButton(close);
		close.requestFocusInWindow();
	}

	/** The result rows: as wide as the list's window, so the state column is never pushed out of sight. */
	private static final class FitWidth extends JPanel implements javax.swing.Scrollable {
		private static final long serialVersionUID = 1L;

		FitWidth() {
			super(new GridBagLayout());
		}

		@Override
		public java.awt.Dimension getPreferredScrollableViewportSize() {
			return getPreferredSize();
		}

		@Override
		public int getScrollableUnitIncrement(java.awt.Rectangle visible, int orientation, int direction) {
			return 16;
		}

		@Override
		public int getScrollableBlockIncrement(java.awt.Rectangle visible, int orientation, int direction) {
			return 64;
		}

		@Override
		public boolean getScrollableTracksViewportWidth() {
			return true;
		}

		@Override
		public boolean getScrollableTracksViewportHeight() {
			return false;
		}
	}

	private static String state(Result result) {
		return switch (result.state()) {
			case SHARED -> tr("share.state.shared");
			case PRIVATE -> tr("share.state.private");
			case FAILED -> tr("share.state.failed");
			case NOT_STARTED -> tr("share.state.not.started");
		};
	}

	/** After public links were refused: who should get the files instead. */
	private void askPeople() {
		var emails = new JTextField(30);
		emails.putClientProperty("JTextField.placeholderText", tr("share.emails.hint"));
		var notify = new JCheckBox(tr("share.notify"), true);
		var problem = Dialogs.note(" ", Dialogs.warning());
		var form = Dialogs.form();
		var at = Dialogs.at();
		form.add(Dialogs.text(tr("share.people.ask")), at);
		at.gridy++;
		at.fill = GridBagConstraints.HORIZONTAL;
		form.add(emails, at);
		at.gridy++;
		at.fill = GridBagConstraints.NONE;
		form.add(notify, at);
		at.gridy++;
		form.add(problem, at);
		var share = new JButton(tr("share.button"));
		share.addActionListener(e -> {
			var to = addresses(emails.getText());
			if (to.isEmpty()) {
				problem.setText(Dialogs.wrapped(tr("share.emails.missing")));
				return;
			}
			again(new Access(false, to, notify.isSelected(), null));
		});
		var back = new JButton(tr("common.back"));
		back.addActionListener(e -> results(run));
		Dialogs.lay(dialog, form, share, back);
		dialog.getRootPane().setDefaultButton(share);
		emails.requestFocusInWindow();
	}

	/** Take back what was uploaded, after asking. */
	private void remove() {
		if (!Dialogs.confirm(dialog, tr("share.remove"), tr("share.remove.confirm"))) {
			return;
		}
		var held = run;
		var form = Dialogs.form();
		form.add(Dialogs.text(tr("share.removing")), Dialogs.at());
		Dialogs.lay(dialog, form, closeButton());
		background(() -> {
			DriveShare.remove(held);
			SwingUtilities.invokeLater(() -> {
				if (closed) {
					return;
				}
				var done = Dialogs.form();
				done.add(Dialogs.text(tr("share.removed")), Dialogs.at());
				var close = closeButton();
				Dialogs.lay(dialog, done, close);
				dialog.getRootPane().setDefaultButton(close);
			});
		});
	}

	private void failed(String message) {
		var form = Dialogs.form();
		form.add(Dialogs.note(message, Dialogs.warning()), Dialogs.at());
		var close = closeButton();
		Dialogs.lay(dialog, form, close);
		dialog.getRootPane().setDefaultButton(close);
	}

	// ------------------------------------------------------------------ work

	@FunctionalInterface
	private interface Work {
		void run() throws Exception;
	}

	/** Run off the event thread; a failure of the whole step shows as the failed step. */
	private void background(Work work) {
		Thread.ofVirtual().name("nuclr-gdrive-share").start(() -> {
			try {
				work.run();
			} catch (Exception e) {
				log.info("Sharing to Google Drive failed: {}", e.toString());
				String message = Errors.message(e);
				SwingUtilities.invokeLater(() -> {
					if (!closed) {
						failed(message);
					}
				});
			}
		});
	}

	private static void copy(String text) {
		try {
			Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
		} catch (RuntimeException e) {
			log.info("Could not reach the clipboard: {}", e.toString());
		}
	}

	private JButton cancelButton() {
		var cancel = new JButton(tr("common.cancel"));
		cancel.addActionListener(e -> dialog.dispose());
		return cancel;
	}

	private JButton closeButton() {
		var close = new JButton(tr("common.close"));
		close.addActionListener(e -> dialog.dispose());
		return close;
	}
}
