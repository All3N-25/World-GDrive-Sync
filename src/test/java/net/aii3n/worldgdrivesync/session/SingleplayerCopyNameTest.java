package net.aii3n.worldgdrivesync.session;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SingleplayerCopyNameTest {
	private static final Instant SAVED_AT = Instant.parse("2026-11-24T18:00:00Z");

	@Test
	void defaultNamesDistinguishEverySourceKind() {
		Backup regular = new Backup("b1", new BackupLabel(3, SAVED_AT, Optional.empty()));
		Backup unmerged = new Backup("b2", new BackupLabel(2, SAVED_AT,
				Optional.of(new CrashedSession("id", "Alice", SAVED_AT))));

		assertEquals("Survival (Rev 5)", SingleplayerCopyName.defaultName("Survival", new CopySource.CurrentSave(5)));
		assertEquals("Survival (Pending Upload)", SingleplayerCopyName.defaultName("Survival", new CopySource.LocalPendingUpload(5)));
		assertEquals("Survival (Backup Rev 3)", SingleplayerCopyName.defaultName("Survival", new CopySource.FromBackup(regular)));
		assertEquals("Survival (Unmerged Rev 2)", SingleplayerCopyName.defaultName("Survival", new CopySource.FromBackup(unmerged)));
	}

	@Test
	void switchingSourceUpdatesDefaultUntilManuallyEdited() {
		CopySource current = new CopySource.CurrentSave(4);
		Backup backup = new Backup("b1", new BackupLabel(2, SAVED_AT, Optional.empty()));
		CopySource fromBackup = new CopySource.FromBackup(backup);
		CopySource pending = new CopySource.LocalPendingUpload(4);

		SingleplayerCopyName model = new SingleplayerCopyName("Our World", current);
		assertEquals("Our World (Rev 4)", model.currentName());
		assertTrue(model.canSubmit());

		model.selectSource(fromBackup);
		assertEquals("Our World (Backup Rev 2)", model.currentName());

		model.editName("My Solo Base");
		assertEquals("My Solo Base", model.currentName());
		assertTrue(model.canSubmit());

		model.selectSource(pending);
		assertEquals("My Solo Base", model.currentName());

		model.editName("   ");
		assertFalse(model.canSubmit());
	}

	@Test
	void folderNameSanitizesIllegalCharactersAndTrailingDotsAndSpaces() {
		assertEquals("My World (Rev 2)", SingleplayerCopyName.folderNameFor("  My World (Rev 2)  "));
		assertEquals("a_b_c_d_e_f_g_h_i_", SingleplayerCopyName.folderNameFor("a\\b/c:d*e?f\"g<h>i|"));
		assertEquals("Trailing", SingleplayerCopyName.folderNameFor("Trailing...  "));
		assertEquals("World", SingleplayerCopyName.folderNameFor("   ...   "));
		assertEquals("World", SingleplayerCopyName.folderNameFor(""));
	}

	@ParameterizedTest
	@ValueSource(strings = {"CON", "prn", "Aux", "nul", "COM1", "com9", "LPT1", "lpt9", "CON.txt"})
	void folderNameAvoidsWindowsReservedDeviceNames(String reserved) {
		String sanitized = SingleplayerCopyName.folderNameFor(reserved);
		assertFalse(sanitized.equalsIgnoreCase(reserved));
		assertTrue(sanitized.startsWith("_"));
	}
}
