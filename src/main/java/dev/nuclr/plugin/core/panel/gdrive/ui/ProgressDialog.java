package dev.nuclr.plugin.core.panel.gdrive.ui;

import static dev.nuclr.plugin.core.panel.gdrive.Messages.tr;

import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.SwingUtilities;

import dev.nuclr.plugin.core.panel.gdrive.service.Transfer;
import lombok.extern.slf4j.Slf4j;

/**
 * The window over a copy, a delete or any other work that talks to Google. The work runs on its
 * own thread; this dialog is modal, so the caller waits here while the window stays alive.
 * Cancel and Escape ask the work to stop; the dialog closes when the work has.
 */
@Slf4j
public final class ProgressDialog {

	private ProgressDialog() {
	}

	/** Run {@code work} under the dialog. Call on the event thread; returns when the work ended. */
	public static void run(String title, Consumer<Transfer.Watch> work) {
		var owner = Dialogs.active();
		var item = new JLabel(tr("progress.preparing"));
		var bar = new JProgressBar(0, 100);
		bar.setIndeterminate(true);
		var cancel = new JButton(tr("common.cancel"));

		var dialog = new JDialog(owner, title, JDialog.ModalityType.APPLICATION_MODAL);
		dialog.setDefaultCloseOperation(JDialog.DO_NOTHING_ON_CLOSE);
		var north = new JPanel(new BorderLayout(0, 6));
		north.add(item, BorderLayout.NORTH);
		north.add(bar, BorderLayout.CENTER);
		var south = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
		south.add(cancel);
		var content = new JPanel(new BorderLayout(0, 10));
		content.setBorder(BorderFactory.createEmptyBorder(14, 18, 12, 18));
		content.add(north, BorderLayout.CENTER);
		content.add(south, BorderLayout.SOUTH);
		dialog.setContentPane(content);
		dialog.pack();
		dialog.setMinimumSize(new Dimension(460, dialog.getHeight()));
		dialog.setLocationRelativeTo(owner);

		var cancelled = new AtomicBoolean();
		Runnable stop = () -> {
			cancelled.set(true);
			cancel.setEnabled(false);
			item.setText(tr("progress.cancelling"));
		};
		cancel.addActionListener(event -> stop.run());
		Dialogs.closeOnEscape(dialog, stop);

		var watch = new Transfer.Watch() {
			private volatile long painted;

			@Override
			public void item(String name) {
				SwingUtilities.invokeLater(() -> {
					if (!cancelled.get()) {
						item.setText(name == null ? "" : name);
					}
					bar.setIndeterminate(true);
				});
			}

			@Override
			public void bytes(long done, long total) {
				long now = System.currentTimeMillis();
				if (now - painted < 80 && (total <= 0 || done < total)) {
					return; // a fast copy reports far more often than the eye needs
				}
				painted = now;
				SwingUtilities.invokeLater(() -> {
					bar.setIndeterminate(total <= 0);
					if (total > 0) {
						bar.setValue((int) Math.min(100, done * 100 / total));
					}
				});
			}

			@Override
			public boolean cancelled() {
				return cancelled.get();
			}
		};

		Thread.ofVirtual().name("nuclr-gdrive-work").start(() -> {
			try {
				work.accept(watch);
			} catch (RuntimeException | StackOverflowError e) {
				log.error("{} failed: {}", title, e.getMessage(), e);
			} finally {
				SwingUtilities.invokeLater(dialog::dispose);
			}
		});
		dialog.setVisible(true); // waits here, with the window alive, until the work disposes it
	}
}
