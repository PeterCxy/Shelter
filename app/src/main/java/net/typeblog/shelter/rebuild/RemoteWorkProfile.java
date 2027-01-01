package net.typeblog.shelter.rebuild;

import android.app.PendingIntent;
import android.content.Context;
import android.graphics.Bitmap;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.os.UserHandle;
import android.os.UserManager;

import net.typeblog.shelter.services.IRebuildAuthorizer;
import net.typeblog.shelter.services.IRebuildIdentityCallback;
import net.typeblog.shelter.services.IRebuildInstallCallback;
import net.typeblog.shelter.services.IRebuildResetCallback;
import net.typeblog.shelter.services.IRebuildService;
import net.typeblog.shelter.services.IShelterService;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

// The personal profile's view of IRebuildService
public class RemoteWorkProfile implements WorkProfile, AppResetRunner.Resetter {
    public interface ConfirmationHandler {
        // Show this to the user as soon as possible
        void onConfirmationRequired(PendingIntent confirmation);
    }

    private static final int UIDS_PER_USER = 100000;
    private static final int MAX_SCAN_SIZE = 32 * 1024 * 1024;
    // For Android to begin with, or to finish after the user has come back from the confirmation
    private static final long INSTALL_TIMEOUT = 5 * 60 * 1000;

    private final UserManager mUserManager;
    private final IShelterService mShelterService;
    private final IRebuildService mService;
    private final ConfirmationHandler mConfirmationHandler;

    private final Object mLock = new Object();
    // Protected by mLock. Long.MAX_VALUE while the user is looking at a confirmation dialog.
    private long mInstallDeadline = 0;
    private boolean mInstallPermissionRequested = false;

    public RemoteWorkProfile(Context context, IBinder shelterService, ConfirmationHandler handler) throws IOException {
        mUserManager = context.getSystemService(UserManager.class);
        mShelterService = IShelterService.Stub.asInterface(shelterService);
        mConfirmationHandler = handler;
        try {
            mService = mShelterService.getRebuildService();
        } catch (RemoteException | RuntimeException e) {
            throw new IOException(e);
        }
        if (mService == null) throw new IOException("No rebuild service");
    }

    public IShelterService getShelterService() {
        return mShelterService;
    }

    public boolean isAlive() {
        try {
            mShelterService.ping();
            return true;
        } catch (RemoteException | RuntimeException e) {
            return false;
        }
    }

    private interface RemoteCall<T> {
        T run() throws RemoteException;
    }

    private static <T> T call(RemoteCall<T> call) throws IOException {
        try {
            return call.run();
        } catch (RemoteException | RuntimeException e) {
            throw new IOException(e);
        }
    }

    @Override
    public Identity identify() throws IOException {
        AtomicReference<Identity> result = new AtomicReference<>();
        call(() -> {
            mService.identify(new IRebuildIdentityCallback.Stub() {
                @Override
                public void onIdentity(Bundle bundle) {
                    // The profile is whatever the kernel says it is
                    int uid = Binder.getCallingUid();
                    if (uid == Process.myUid() || uid % UIDS_PER_USER != Process.myUid() % UIDS_PER_USER) return;
                    Identity identity = new Identity();
                    identity.serial = mUserManager.getSerialNumberForUser(UserHandle.getUserHandleForUid(uid));
                    identity.instanceId = bundle.getString("instance_id");
                    identity.profileOwner = bundle.getBoolean("profile_owner");
                    identity.managedProfile = bundle.getBoolean("managed_profile");
                    identity.unlocked = bundle.getBoolean("unlocked");
                    identity.removable = bundle.getBoolean("removable");
                    result.set(identity);
                }
            });
            return null;
        });
        if (result.get() == null) throw new IOException("Not Shelter");
        return result.get();
    }

    @Override
    public Scan scan() throws IOException {
        ParcelFileDescriptor fd = call(mService::scan);
        try (InputStream is = new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
            JSONObject json = new JSONObject(JsonUtil.readText(is, MAX_SCAN_SIZE));
            Scan ret = new Scan();
            ret.apps = new ArrayList<>();
            JSONArray apps = json.getJSONArray("apps");
            for (int i = 0; i < apps.length(); i++) ret.apps.add(AppEntry.fromJson(apps.getJSONObject(i)));
            ret.apps.sort((a, b) -> a.label.compareToIgnoreCase(b.label));
            ret.settings = json.getJSONObject("settings");
            return ret;
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    @Override
    public InputStream openApk(String packageName, int index) throws IOException {
        return new ParcelFileDescriptor.AutoCloseInputStream(call(() -> mService.openApk(packageName, index)));
    }

    public Bitmap loadIcon(String packageName, int size) throws IOException {
        return call(() -> mService.loadIcon(packageName, size));
    }

    @Override
    public RebuildError removeProfile(String operationId, String instanceId, WipeGuard.Authorizer authorizer) throws IOException {
        return RebuildError.valueOf(call(() -> mService.removeProfile(operationId, instanceId,
                new IRebuildAuthorizer.Stub() {
                    @Override
                    public boolean authorize(String operation, String instance) {
                        try {
                            return authorizer.authorize(operation, instance);
                        } catch (Exception e) {
                            return false;
                        }
                    }
                })));
    }

    @Override
    public InstalledApp query(String packageName) throws IOException {
        Bundle bundle = call(() -> mService.query(packageName));
        if (bundle == null) return null;
        InstalledApp ret = new InstalledApp();
        ret.versionCode = bundle.getLong("version_code");
        ret.signers = bundle.getStringArrayList("signers");
        return ret;
    }

    @Override
    public InstallResult install(String packageName, List<File> apks) throws IOException {
        ParcelFileDescriptor[] fds = new ParcelFileDescriptor[apks.size()];
        long[] sizes = new long[apks.size()];
        AtomicReference<InstallResult> result = new AtomicReference<>();
        IBinder.DeathRecipient death = () -> {
            synchronized (mLock) {
                mLock.notifyAll();
            }
        };
        IBinder binder = mService.asBinder();
        try {
            binder.linkToDeath(death, 0);
        } catch (RemoteException e) {
            throw new IOException(e);
        }
        try {
            for (int i = 0; i < fds.length; i++) {
                fds[i] = ParcelFileDescriptor.open(apks.get(i), ParcelFileDescriptor.MODE_READ_ONLY);
                sizes[i] = apks.get(i).length();
            }
            requestInstallPermission(binder);
            synchronized (mLock) {
                mInstallDeadline = SystemClock.elapsedRealtime() + INSTALL_TIMEOUT;
            }
            call(() -> {
                mService.install(packageName, fds, sizes, new IRebuildInstallCallback.Stub() {
                    @Override
                    public void onUserActionRequired(PendingIntent confirmation) {
                        synchronized (mLock) {
                            mInstallDeadline = Long.MAX_VALUE;
                        }
                        mConfirmationHandler.onConfirmationRequired(confirmation);
                    }

                    @Override
                    public void onFinished(boolean success, String message, long copyMillis, long systemMillis) {
                        InstallResult ret = new InstallResult();
                        ret.success = success;
                        ret.message = message;
                        ret.copyMillis = copyMillis;
                        ret.systemMillis = systemMillis;
                        synchronized (mLock) {
                            result.set(ret);
                            mLock.notifyAll();
                        }
                    }
                });
                return null;
            });
            return waitForInstall(packageName, binder, result);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } finally {
            binder.unlinkToDeath(death, 0);
            // These have been duplicated while being sent
            for (ParcelFileDescriptor fd : fds) {
                if (fd != null) fd.close();
            }
        }
    }

    // A new profile doesn't allow Shelter to install anything yet. Android would ask by itself, but
    // it also throws away whatever was about to be installed at that time. Ask just once: if the
    // user declines, Android's own messages are still the best explanation.
    private void requestInstallPermission(IBinder binder) throws IOException, InterruptedException {
        if (mInstallPermissionRequested) return;
        PendingIntent request = call(mService::getInstallPermissionRequest);
        if (request == null) return;
        mInstallPermissionRequested = true;
        synchronized (mLock) {
            mInstallDeadline = Long.MAX_VALUE;
        }
        mConfirmationHandler.onConfirmationRequired(request);
        synchronized (mLock) {
            while (mInstallDeadline == Long.MAX_VALUE) {
                if (!binder.isBinderAlive()) throw new IOException("Connection lost");
                mLock.wait(INSTALL_TIMEOUT);
            }
        }
    }

    private InstallResult waitForInstall(String packageName, IBinder binder,
                                         AtomicReference<InstallResult> result) throws IOException, InterruptedException {
        synchronized (mLock) {
            while (result.get() == null) {
                if (!binder.isBinderAlive()) throw new IOException("Connection lost");
                long remaining = mInstallDeadline - SystemClock.elapsedRealtime();
                if (remaining <= 0) break;
                mLock.wait(Math.min(remaining, INSTALL_TIMEOUT));
            }
            if (result.get() != null) return result.get();
        }
        call(() -> {
            mService.abandonInstall(packageName);
            return null;
        });
        InstallResult ret = new InstallResult();
        ret.message = "TIMED_OUT";
        return ret;
    }

    // Whatever we wanted the user to confirm is gone, so there should be a result soon
    public void onConfirmationClosed() {
        synchronized (mLock) {
            if (mInstallDeadline == Long.MAX_VALUE) {
                mInstallDeadline = SystemClock.elapsedRealtime() + INSTALL_TIMEOUT;
                mLock.notifyAll();
            }
        }
    }

    @Override
    public boolean installExisting(String packageName) throws IOException {
        return call(() -> mService.installExisting(packageName));
    }

    @Override
    public boolean enableSystemApp(String packageName) throws IOException {
        return call(() -> mService.enableSystemApp(packageName));
    }

    @Override
    public boolean setFrozen(String packageName, boolean frozen) throws IOException {
        return call(() -> mService.setFrozen(packageName, frozen));
    }

    @Override
    public void applySettings(JSONObject settings) throws IOException {
        call(() -> {
            mService.applySettings(settings.toString());
            return null;
        });
    }

    @Override
    public void reset(String packageName, AppResetRunner.Callback callback) throws IOException {
        call(() -> {
            mService.clearAppData(packageName, new IRebuildResetCallback.Stub() {
                @Override
                public void onFinished(String result) {
                    callback.onFinished(AppResetRunner.Result.parse(result));
                }
            });
            return null;
        });
    }
}
