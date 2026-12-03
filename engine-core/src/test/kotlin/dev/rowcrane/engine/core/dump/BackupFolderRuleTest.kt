package dev.rowcrane.engine.core.dump

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

class BackupFolderRuleTest {
    private fun perms(text: String): Set<PosixFilePermission> = PosixFilePermissions.fromString(text)

    private fun decide(exists: Boolean, dir: Boolean, owned: Boolean, permissions: Set<PosixFilePermission>?) =
        BackupFolderRule.decide(exists, dir, owned, permissions)

    @Test
    fun `a path that does not exist is created`() {
        assertEquals(BackupFolderAction.CREATE, decide(false, false, false, null))
        assertEquals(BackupFolderAction.CREATE, decide(false, false, true, perms("rwx------")))
    }

    @Test
    fun `something that is not a directory stops the restore`() {
        assertEquals(BackupFolderAction.REFUSE_NOT_DIRECTORY, decide(true, false, true, null))
        assertEquals(BackupFolderAction.REFUSE_NOT_DIRECTORY, decide(true, false, true, perms("rwx------")))
    }

    @Test
    fun `an owner-only directory of the user is kept`() {
        assertEquals(BackupFolderAction.KEEP, decide(true, true, true, perms("rwx------")))
        assertEquals(BackupFolderAction.KEEP, decide(true, true, true, perms("r-x------")))
    }

    @Test
    fun `a directory of the user that others can reach is tightened`() {
        listOf("rwxr-xr-x", "rwxrwx---", "rwx---r--", "rwx-----x", "rwxrwxrwx").forEach {
            assertEquals(BackupFolderAction.TIGHTEN, decide(true, true, true, perms(it)), it)
        }
    }

    @Test
    fun `a directory of another user stops the restore, whatever its permissions`() {
        listOf("rwx------", "rwxr-xr-x").forEach {
            assertEquals(BackupFolderAction.REFUSE_NOT_OWNED, decide(true, true, false, perms(it)), it)
        }
    }

    @Test
    fun `without POSIX permissions an existing directory is kept`() {
        assertEquals(BackupFolderAction.KEEP, decide(true, true, false, null))
        assertEquals(BackupFolderAction.KEEP, decide(true, true, true, null))
    }

    @Test
    fun `only the refusals have a message and it names the path`() {
        assertEquals(
            MessageText("restore.backup.folder.not.directory", listOf("/h/.rowcrane/backups")),
            BackupFolderRule.refusal(BackupFolderAction.REFUSE_NOT_DIRECTORY, "/h/.rowcrane/backups"),
        )
        assertEquals(
            MessageText("restore.backup.folder.not.owned", listOf("/h/.rowcrane/backups")),
            BackupFolderRule.refusal(BackupFolderAction.REFUSE_NOT_OWNED, "/h/.rowcrane/backups"),
        )
        listOf(BackupFolderAction.CREATE, BackupFolderAction.KEEP, BackupFolderAction.TIGHTEN).forEach {
            assertNull(BackupFolderRule.refusal(it, "/h"), it.name)
        }
    }

    @Test
    fun `the parent folder is created, kept or refused`() {
        assertEquals(BackupFolderAction.CREATE, BackupFolderRule.decideParent(false, false, false))
        assertEquals(BackupFolderAction.CREATE, BackupFolderRule.decideParent(false, true, true))
        assertEquals(BackupFolderAction.REFUSE_NOT_DIRECTORY, BackupFolderRule.decideParent(true, false, true))
        assertEquals(BackupFolderAction.REFUSE_NOT_DIRECTORY, BackupFolderRule.decideParent(true, false, false))
        assertEquals(BackupFolderAction.REFUSE_NOT_OWNED, BackupFolderRule.decideParent(true, true, false))
        assertEquals(BackupFolderAction.KEEP, BackupFolderRule.decideParent(true, true, true))
    }

    @org.junit.jupiter.api.Test
    fun `a refused parent has its own messages and nothing else is refused`() {
        org.junit.jupiter.api.Assertions.assertEquals(
            MessageText("restore.backup.parent.not.directory", listOf("/h/.rowcrane")),
            BackupFolderRule.parentRefusal(BackupFolderAction.REFUSE_NOT_DIRECTORY, "/h/.rowcrane"),
        )
        org.junit.jupiter.api.Assertions.assertEquals(
            MessageText("restore.backup.parent.not.owned", listOf("/h/.rowcrane")),
            BackupFolderRule.parentRefusal(BackupFolderAction.REFUSE_NOT_OWNED, "/h/.rowcrane"),
        )
        for (action in listOf(BackupFolderAction.CREATE, BackupFolderAction.KEEP, BackupFolderAction.TIGHTEN)) {
            org.junit.jupiter.api.Assertions.assertNull(BackupFolderRule.parentRefusal(action, "/h/.rowcrane"))
        }
    }
}
