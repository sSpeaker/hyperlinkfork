package io.github.sspeaker.hyperlinkfork;

import android.app.backup.BackupAgent;
import android.app.backup.BackupDataInput;
import android.app.backup.BackupDataOutput;
import android.app.backup.FullBackupDataOutput;
import android.os.ParcelFileDescriptor;

import java.io.IOException;

/** Android's own backup copies files only (see res/xml/backup.xml), but the switches live in the system: they go through a file. */
public class Backup extends BackupAgent {
    @Override public void onBackup(ParcelFileDescriptor old, BackupDataOutput data, ParcelFileDescriptor state) {}
    @Override public void onRestore(BackupDataInput data, int version, ParcelFileDescriptor state) {}

    @Override public void onFullBackup(FullBackupDataOutput data) throws IOException {
        Rules.saveSwitches(this);
        super.onFullBackup(data);
    }

    @Override public void onRestoreFinished() {
        Rules.restoreSwitches(this);
        Extension.restored(this);
    }
}
