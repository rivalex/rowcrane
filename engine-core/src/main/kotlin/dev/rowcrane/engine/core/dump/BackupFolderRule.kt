package dev.rowcrane.engine.core.dump

import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

/** What to do with the folder that holds the backups of replace restores. */
public enum class BackupFolderAction {
    /** The path does not exist: create it owner-only. */
    CREATE,

    /** A directory of the user that is owner-only already, or on a file system with no POSIX permissions. */
    KEEP,

    /** A directory of the user that other users can reach: set it to owner-only. */
    TIGHTEN,

    /** Something that is not a directory is at the path: stop. */
    REFUSE_NOT_DIRECTORY,

    /** A directory of another user is at the path: stop. */
    REFUSE_NOT_OWNED,
}

/** The rule for the backup folder: backups must not be readable by other local users. */
public object BackupFolderRule {
    /** `rwx------`. */
    public val OWNER_ONLY: Set<PosixFilePermission> = PosixFilePermissions.fromString("rwx------")

    /**
     * Decides from what was found at the path. [permissions] is null when the file system has no POSIX permissions
     * (or the path is no directory): then nothing is tightened and the owner is not looked at. [ownedByUser] is read
     * only when [permissions] is not null.
     */
    public fun decide(
        exists: Boolean,
        isDirectory: Boolean,
        ownedByUser: Boolean,
        permissions: Set<PosixFilePermission>?,
    ): BackupFolderAction = when {
        !exists -> BackupFolderAction.CREATE
        !isDirectory -> BackupFolderAction.REFUSE_NOT_DIRECTORY
        permissions == null -> BackupFolderAction.KEEP
        !ownedByUser -> BackupFolderAction.REFUSE_NOT_OWNED
        permissions.any { it !in OWNER_ONLY } -> BackupFolderAction.TIGHTEN
        else -> BackupFolderAction.KEEP
    }

    /**
     * Decides for the folder that holds the backup folder (`~/.rowcrane`): created when missing, kept when it is a
     * directory of the user, else a refusal. [ownedByUser] is true on a file system with no owner to look at.
     */
    public fun decideParent(exists: Boolean, isDirectory: Boolean, ownedByUser: Boolean): BackupFolderAction = when {
        !exists -> BackupFolderAction.CREATE
        !isDirectory -> BackupFolderAction.REFUSE_NOT_DIRECTORY
        !ownedByUser -> BackupFolderAction.REFUSE_NOT_OWNED
        else -> BackupFolderAction.KEEP
    }

    /** The message that names [path], the folder that holds the backup folder, when the restore must stop, else null. */
    public fun parentRefusal(action: BackupFolderAction, path: String): MessageText? = when (action) {
        BackupFolderAction.REFUSE_NOT_DIRECTORY -> MessageText("restore.backup.parent.not.directory", listOf(path))
        BackupFolderAction.REFUSE_NOT_OWNED -> MessageText("restore.backup.parent.not.owned", listOf(path))
        BackupFolderAction.CREATE, BackupFolderAction.KEEP, BackupFolderAction.TIGHTEN -> null
    }

    /** The message that names [path] when the restore must stop, else null. */
    public fun refusal(action: BackupFolderAction, path: String): MessageText? = when (action) {
        BackupFolderAction.REFUSE_NOT_DIRECTORY -> MessageText("restore.backup.folder.not.directory", listOf(path))
        BackupFolderAction.REFUSE_NOT_OWNED -> MessageText("restore.backup.folder.not.owned", listOf(path))
        BackupFolderAction.CREATE, BackupFolderAction.KEEP, BackupFolderAction.TIGHTEN -> null
    }
}
