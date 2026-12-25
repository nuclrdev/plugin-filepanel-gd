package dev.nuclr.plugin.core.panel.gdrive.ui;

import static dev.nuclr.plugin.core.panel.gdrive.Messages.tr;

import java.awt.Component;
import java.awt.Desktop;
import java.awt.Dialog;
import java.awt.GridBagConstraints;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPasswordField;
import javax.swing.JRadioButton;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;

import dev.nuclr.plugin.core.panel.gdrive.Drive;
import dev.nuclr.plugin.core.panel.gdrive.Errors;
import dev.nuclr.plugin.core.panel.gdrive.auth.Account;
import dev.nuclr.plugin.core.panel.gdrive.auth.GoogleOAuth;
import dev.nuclr.plugin.core.panel.gdrive.auth.OAuthClient;
import dev.nuclr.plugin.core.panel.gdrive.auth.SignIn;
import lombok.extern.slf4j.Slf4j;

/**
 * Connect a Google account. The dialog says what Commander will be able to see before anything
 * is asked of Google, and the sign-in itself happens in the user's browser.
 *
 * <p>Two ways in: Nuclr's own client, which sees only the files Commander uploads (enough to
 * share), and the user's own Google client, which sees the whole Drive. Signing in is also the
 * test of an own client: a wrong ID, a disabled Drive API or a permission left unticked each
 * come back as their own message.
 */
@Slf4j
public final class ConnectDialog {

	/** How long the browser may take before the dialog gives up waiting. */
	private static final Duration TIMEOUT = Duration.ofMinutes(5);

	private final JDialog dialog;
	private final Drive.Services services;
	private final AtomicBoolean cancelled = new AtomicBoolean();
	private Account result;

	private ConnectDialog(Component owner, Drive.Services services) {
		this.services = services;
		this.dialog = new JDialog(owner == null ? null : SwingUtilities.getWindowAncestor(owner), tr("connect.title"),
				Dialog.ModalityType.APPLICATION_MODAL);
		dialog.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
		Dialogs.closeOnEscape(dialog, dialog::dispose);
		dialog.addWindowListener(new WindowAdapter() {
			@Override
			public void windowClosed(WindowEvent event) {
				cancelled.set(true); // stops a sign-in still waiting for the browser
			}
		});
	}

	/**
	 * Ask the user to sign in. Blocks until the dialog closes; call on the event thread.
	 *
	 * @param wholeDrive start on "my own Google client", for the user who asked to see everything
	 * @return the account, or empty when the dialog was closed without one
	 */
	public static Optional<Account> show(Component owner, Drive.Services services, boolean wholeDrive) {
		var connect = new ConnectDialog(owner, services);
		connect.build(wholeDrive);
		connect.dialog.setLocationRelativeTo(owner);
		connect.dialog.setVisible(true);
		return Optional.ofNullable(connect.result);
	}

	private void build(boolean wholeDrive) {
		boolean builtIn = OAuthClient.builtIn().usable();
		var form = Dialogs.form();
		var at = Dialogs.at();
		at.gridwidth = 2;

		form.add(Dialogs.text(tr("connect.disclosure")), at);
		at.gridy++;

		var simple = new JRadioButton(tr("connect.mode.simple"));
		var own = new JRadioButton(tr("connect.mode.own"));
		var group = new ButtonGroup();
		group.add(simple);
		group.add(own);
		if (builtIn) {
			form.add(simple, at);
			at.gridy++;
			form.add(Dialogs.note(tr("connect.mode.simple.hint"), Dialogs.muted()), at);
			at.gridy++;
			form.add(own, at);
			at.gridy++;
		}
		form.add(Dialogs.note(tr("connect.mode.own.hint"), Dialogs.muted()), at);
		at.gridy++;

		var clientId = new JTextField(34);
		var secret = new JPasswordField(34);
		at.gridwidth = 1;
		at.weightx = 0;
		form.add(new JLabel(tr("connect.client.id")), at);
		at.gridx = 1;
		at.weightx = 1;
		at.fill = GridBagConstraints.HORIZONTAL;
		form.add(clientId, at);
		at.gridx = 0;
		at.gridy++;
		at.weightx = 0;
		at.fill = GridBagConstraints.NONE;
		form.add(new JLabel(tr("connect.client.secret")), at);
		at.gridx = 1;
		at.weightx = 1;
		at.fill = GridBagConstraints.HORIZONTAL;
		form.add(secret, at);
		at.gridx = 0;
		at.gridy++;
		at.gridwidth = 2;
		at.fill = GridBagConstraints.NONE;

		var status = Dialogs.text(" ");
		form.add(status, at);

		Runnable modes = () -> {
			boolean ownSelected = !builtIn || own.isSelected();
			clientId.setEnabled(ownSelected);
			secret.setEnabled(ownSelected);
		};
		simple.addActionListener(e -> modes.run());
		own.addActionListener(e -> modes.run());
		if (builtIn && !wholeDrive) {
			simple.setSelected(true);
		} else {
			own.setSelected(true);
		}
		modes.run();

		var signIn = new JButton(tr("connect.signin"));
		var cancel = new JButton(tr("common.cancel"));
		cancel.addActionListener(e -> dialog.dispose());
		signIn.addActionListener(e -> {
			boolean ownSelected = !builtIn || own.isSelected();
			OAuthClient client = ownSelected ? new OAuthClient(clientId.getText(), new String(secret.getPassword()))
					: OAuthClient.builtIn();
			if (!client.usable()) {
				status.setText(Dialogs.wrapped(tr("connect.client.missing")));
				status.setForeground(Dialogs.warning());
				return;
			}
			signIn.setEnabled(false);
			status.setForeground(new JLabel().getForeground());
			status.setText(Dialogs.wrapped(tr("connect.waiting")));
			start(client, ownSelected, signIn, status);
		});
		Dialogs.lay(dialog, form, signIn, cancel);
		dialog.getRootPane().setDefaultButton(signIn);
	}

	private void start(OAuthClient client, boolean own, JButton signIn, JLabel status) {
		// Nuclr's client is allowed drive.file only; the whole Drive needs the user's own.
		String scope = own ? GoogleOAuth.SCOPE_FULL : GoogleOAuth.SCOPE_FILE;
		Thread.ofVirtual().name("nuclr-gdrive-signin").start(() -> {
			try {
				var account = SignIn.run(services, client, own, scope, page -> Desktop.getDesktop().browse(page),
						cancelled::get, TIMEOUT);
				SwingUtilities.invokeLater(() -> {
					result = account;
					dialog.dispose();
				});
			} catch (Exception e) {
				if (cancelled.get()) {
					return;
				}
				log.info("Google sign-in failed: {}", e.toString());
				String message = Errors.message(e);
				SwingUtilities.invokeLater(() -> {
					status.setForeground(Dialogs.warning());
					status.setText(Dialogs.wrapped(message));
					signIn.setEnabled(true);
					dialog.pack();
				});
			}
		});
	}
}
