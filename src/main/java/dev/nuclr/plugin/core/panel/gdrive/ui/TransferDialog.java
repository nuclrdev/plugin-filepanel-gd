package dev.nuclr.plugin.core.panel.gdrive.ui;

import static dev.nuclr.plugin.core.panel.gdrive.Messages.tr;

import java.awt.GridBagConstraints;

import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;

import dev.nuclr.plugin.core.panel.gdrive.service.Transfer;

/** The question before a copy or a move: what goes where, and what to do about name clashes. */
public final class TransferDialog {

	/** What the user chose. */
	public record Options(Transfer.Existing existing, boolean pdf) {
	}

	private TransferDialog() {
	}

	/**
	 * @param what      the file's name, or how many items
	 * @param where     where they go, as the user knows the place
	 * @param clashes   whether to ask what happens to files that are already there
	 * @param documents whether to ask how Google Docs are exported
	 * @return the choices, or {@code null} when the user backed out (Cancel or Escape)
	 */
	public static Options ask(String title, String what, String where, boolean clashes, boolean documents) {
		var form = Dialogs.form();
		GridBagConstraints at = Dialogs.at();
		at.gridwidth = 2;
		form.add(Dialogs.text(tr("transfer.ask", what, where)), at);
		at.gridwidth = 1;

		var existing = new JComboBox<>(new String[] { tr("transfer.existing.skip"), tr("transfer.existing.overwrite"),
				tr("transfer.existing.both") });
		if (clashes) {
			at.gridy++;
			at.gridx = 0;
			at.weightx = 0;
			form.add(new JLabel(tr("transfer.existing")), at);
			at.gridx = 1;
			at.weightx = 1;
			form.add(existing, at);
		}
		var format = new JComboBox<>(new String[] { tr("transfer.docs.office"), tr("transfer.docs.pdf") });
		if (documents) {
			at.gridy++;
			at.gridx = 0;
			at.weightx = 0;
			form.add(new JLabel(tr("transfer.docs")), at);
			at.gridx = 1;
			at.weightx = 1;
			form.add(format, at);
		}

		int answer = JOptionPane.showConfirmDialog(Dialogs.active(), form, title, JOptionPane.OK_CANCEL_OPTION,
				JOptionPane.PLAIN_MESSAGE);
		if (answer != JOptionPane.OK_OPTION) {
			return null;
		}
		return new Options(Transfer.Existing.values()[existing.getSelectedIndex()], format.getSelectedIndex() == 1);
	}
}
