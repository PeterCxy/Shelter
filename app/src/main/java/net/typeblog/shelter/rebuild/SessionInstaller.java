package net.typeblog.shelter.rebuild;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.IntentSender;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;

import androidx.core.content.ContextCompat;

import net.typeblog.shelter.services.IRebuildInstallCallback;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

// Installs a (possibly split) application inside the work profile through a PackageInstaller
// session. Android asks the user for confirmation. We are not in the foreground in this profile,
// so the confirmation is handed over as a PendingIntent to the personal profile, which is.
public class SessionInstaller {
    private static final String ACTION_PREFIX = "net.typeblog.shelter.rebuild.SESSION_";

    private final Context mContext;
    private final PackageInstaller mInstaller;

    public SessionInstaller(Context context) {
        mContext = context;
        mInstaller = context.getPackageManager().getPackageInstaller();
    }

    // All of the file descriptors will be closed. onDone is called exactly once.
    public void install(String packageName, ParcelFileDescriptor[] apks, long[] sizes,
                        IRebuildInstallCallback callback, Runnable onDone) {
        new Thread(() -> {
            long start = SystemClock.elapsedRealtime();
            int sessionId = -1;
            try {
                // There can't be another one that is still useful
                abandon(packageName);
                sessionId = createSession(packageName, sizes);
                try (PackageInstaller.Session session = mInstaller.openSession(sessionId)) {
                    byte[] buffer = new byte[256 * 1024];
                    for (int i = 0; i < apks.length; i++) {
                        try (InputStream is = new ParcelFileDescriptor.AutoCloseInputStream(apks[i]);
                             OutputStream os = session.openWrite(i + ".apk", 0, sizes[i])) {
                            int n;
                            while ((n = is.read(buffer)) > -1) os.write(buffer, 0, n);
                            session.fsync(os);
                        }
                    }
                    long copyMillis = SystemClock.elapsedRealtime() - start;
                    session.commit(registerForResult(sessionId, callback, copyMillis, onDone));
                }
            } catch (IOException | RuntimeException e) {
                for (ParcelFileDescriptor apk : apks) {
                    try {
                        apk.close();
                    } catch (IOException e2) {
                        // Already closed
                    }
                }
                if (sessionId != -1) abandonSession(sessionId);
                notifyFinished(callback, false, String.valueOf(e.getMessage()),
                        SystemClock.elapsedRealtime() - start, 0);
                onDone.run();
            }
        }).start();
    }

    private int createSession(String packageName, long[] sizes) throws IOException {
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        // Android will refuse APKs of any other package
        params.setAppPackageName(packageName);
        long total = 0;
        for (long size : sizes) total += size;
        params.setSize(total);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            params.setInstallReason(PackageManager.INSTALL_REASON_USER);
        }
        return mInstaller.createSession(params);
    }

    private IntentSender registerForResult(
            int sessionId, IRebuildInstallCallback callback, long copyMillis, Runnable onDone) {
        long committed = SystemClock.elapsedRealtime();
        String action = ACTION_PREFIX + sessionId;
        ContextCompat.registerReceiver(mContext, new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                    try {
                        callback.onUserActionRequired(PendingIntent.getActivity(mContext, sessionId, confirm,
                                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
                    } catch (RemoteException | RuntimeException e) {
                        // This results in a final status
                        abandonSession(sessionId);
                    }
                    return;
                }
                mContext.unregisterReceiver(this);
                notifyFinished(callback, status == PackageInstaller.STATUS_SUCCESS,
                        intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE),
                        copyMillis, SystemClock.elapsedRealtime() - committed);
                onDone.run();
            }
        }, new IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED);

        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        // The result is filled in by the system
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) flags |= PendingIntent.FLAG_MUTABLE;
        return PendingIntent.getBroadcast(mContext, sessionId,
                new Intent(action).setPackage(mContext.getPackageName()), flags).getIntentSender();
    }

    public void abandon(String packageName) {
        for (PackageInstaller.SessionInfo info : mInstaller.getMySessions()) {
            if (packageName.equals(info.getAppPackageName())) abandonSession(info.getSessionId());
        }
    }

    private void abandonSession(int sessionId) {
        try {
            mInstaller.abandonSession(sessionId);
        } catch (RuntimeException e) {
            // Already gone
        }
    }

    private static void notifyFinished(IRebuildInstallCallback callback, boolean success, String message,
                                       long copyMillis, long systemMillis) {
        try {
            callback.onFinished(success, message, copyMillis, systemMillis);
        } catch (RemoteException e) {
            // The personal profile will find out by itself once it is back
        }
    }
}
