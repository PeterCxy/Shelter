package net.typeblog.shelter.services;

import android.app.PendingIntent;
import android.app.admin.DeviceAdminInfo;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.RemoteException;
import android.os.UserHandle;
import android.os.UserManager;
import android.provider.Settings;

import net.typeblog.shelter.receivers.ShelterDeviceAdminReceiver;
import net.typeblog.shelter.rebuild.AppEntry;
import net.typeblog.shelter.rebuild.AppResetRunner;
import net.typeblog.shelter.rebuild.PackageUtil;
import net.typeblog.shelter.rebuild.RebuildSettings;
import net.typeblog.shelter.rebuild.SessionInstaller;
import net.typeblog.shelter.rebuild.WipeGuard;
import net.typeblog.shelter.util.LocalStorageManager;
import net.typeblog.shelter.util.Utility;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

// The part of Quick Reset and Full Rebuild that has to run inside the work profile.
// There is no way to reach this from outside except through the IShelterService Binder, and on
// top of that, each call verifies that it comes from Shelter's own UID in another profile, which
// is information provided by the kernel and can't be forged.
public class RebuildServiceImpl extends IRebuildService.Stub {
    private static final int UIDS_PER_USER = 100000;

    // Never clear the data of these, even though they have a launcher icon on some devices
    private static final List<String> ESSENTIAL_PACKAGES = Arrays.asList(
            "android",
            "com.android.settings",
            "com.android.systemui",
            "com.android.phone",
            "com.android.managedprovisioning",
            "com.google.android.gms",
            "com.google.android.gsf");

    private static RebuildServiceImpl sInstance = null;
    private static final AtomicInteger sBusy = new AtomicInteger();

    // Whether the process should be kept alive
    static boolean isBusy() {
        return sBusy.get() > 0;
    }

    static synchronized RebuildServiceImpl getInstance(Context context) {
        if (sInstance == null) {
            sInstance = new RebuildServiceImpl(context.getApplicationContext());
        }
        return sInstance;
    }

    private final Context mContext;
    private final DevicePolicyManager mPolicyManager;
    private final UserManager mUserManager;
    private final PackageManager mPackageManager;
    private final ComponentName mAdmin;
    private final WipeGuard mWipeGuard;
    private final SessionInstaller mInstaller;

    private RebuildServiceImpl(Context context) {
        mContext = context;
        mPolicyManager = context.getSystemService(DevicePolicyManager.class);
        mUserManager = context.getSystemService(UserManager.class);
        mPackageManager = context.getPackageManager();
        mAdmin = new ComponentName(context, ShelterDeviceAdminReceiver.class);
        mWipeGuard = new WipeGuard(new WipeEnvironment());
        mInstaller = new SessionInstaller(context);
        refreezeInterrupted();
    }

    // === Caller verification ===
    private boolean isCallerShelterInOtherProfile() {
        int uid = Binder.getCallingUid();
        return uid != Process.myUid()
                && uid % UIDS_PER_USER == Process.myUid() % UIDS_PER_USER
                && mUserManager.getUserProfiles().contains(UserHandle.getUserHandleForUid(uid));
    }

    private void enforceCaller() {
        if (!isCallerShelterInOtherProfile()) throw new SecurityException("Not called by Shelter");
        if (!mPolicyManager.isProfileOwnerApp(mContext.getPackageName()))
            throw new SecurityException("Not the profile owner");
    }

    private interface Action<T> {
        T run() throws Exception;
    }

    // DevicePolicyManager likes to throw all kinds of exceptions, and they are all failures to us
    private boolean attempt(Action<Boolean> action) {
        enforceCaller();
        long token = Binder.clearCallingIdentity();
        try {
            return action.run();
        } catch (Exception e) {
            return false;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    // === Identity ===
    private synchronized String getInstanceId() {
        String id = LocalStorageManager.getInstance().getString(LocalStorageManager.PREF_PROFILE_INSTANCE_ID);
        if (id == null) {
            id = UUID.randomUUID().toString();
            if (!LocalStorageManager.getInstance().setStringSync(LocalStorageManager.PREF_PROFILE_INSTANCE_ID, id))
                throw new IllegalStateException("Cannot save profile ID");
        }
        return id;
    }

    private boolean isManagedProfile() {
        // Throws if we are not the profile owner
        return mPolicyManager.isManagedProfile(mAdmin);
    }

    private boolean isWipePolicyGranted() {
        return mPolicyManager.hasGrantedPolicy(mAdmin, DeviceAdminInfo.USES_POLICY_WIPE_DATA);
    }

    @Override
    public void identify(IRebuildIdentityCallback callback) throws RemoteException {
        enforceCaller();
        Bundle identity = new Bundle();
        identity.putString("instance_id", getInstanceId());
        identity.putBoolean("profile_owner", mPolicyManager.isProfileOwnerApp(mContext.getPackageName()));
        identity.putBoolean("managed_profile", isManagedProfile());
        identity.putBoolean("unlocked", mUserManager.isUserUnlocked());
        identity.putBoolean("removable", isWipePolicyGranted());
        callback.onIdentity(identity);
    }

    // === Scanning ===
    @Override
    public ParcelFileDescriptor scan() {
        enforceCaller();
        try {
            // A pipe, because there is a limit on the size of a Binder transaction
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createReliablePipe();
            new Thread(() -> {
                try (OutputStream os = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                    os.write(doScan().toString().getBytes("UTF-8"));
                } catch (IOException | JSONException | RuntimeException e) {
                    // The reader will fail to parse an incomplete document
                }
            }).start();
            return pipe[0];
        } catch (IOException e) {
            throw new IllegalStateException(e.getMessage());
        }
    }

    private JSONObject doScan() throws JSONException {
        Set<String> protectedPackages = getProtectedPackages();
        JSONArray apps = new JSONArray();
        for (PackageInfo info : mPackageManager.getInstalledPackages(
                PackageUtil.signatureFlags() | PackageManager.MATCH_UNINSTALLED_PACKAGES)) {
            ApplicationInfo app = info.applicationInfo;
            if (app == null || (app.flags & ApplicationInfo.FLAG_INSTALLED) == 0) continue;
            if (info.packageName.equals(mContext.getPackageName())) continue;

            boolean system = (app.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
            boolean hidden = mPolicyManager.isApplicationHidden(mAdmin, info.packageName);
            // All the other system packages come and go with the profile by themselves
            if (system && !hidden && mPackageManager.getLaunchIntentForPackage(info.packageName) == null) continue;

            AppEntry entry = new AppEntry();
            entry.packageName = info.packageName;
            entry.label = mPackageManager.getApplicationLabel(app).toString();
            entry.versionName = info.versionName == null ? "" : info.versionName;
            entry.versionCode = PackageUtil.getVersionCode(info);
            entry.targetSdk = app.targetSdkVersion;
            entry.signers = PackageUtil.getSigners(info);
            entry.system = system;
            entry.hidden = hidden;
            entry.splitCount = info.splitNames == null ? 0 : info.splitNames.length;
            entry.readable = true;
            List<Long> sizes = new ArrayList<>();
            for (File apk : PackageUtil.getApks(app)) {
                sizes.add(apk.length());
                entry.readable &= apk.canRead();
            }
            entry.apkSizes = sizes;
            entry.resettable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    && !protectedPackages.contains(info.packageName);
            apps.put(entry.toJson());
        }
        return new JSONObject()
                .put("apps", apps)
                .put("settings", RebuildSettings.captureInWorkProfile(mPolicyManager, mAdmin));
    }

    private Set<String> getProtectedPackages() {
        Set<String> ret = new HashSet<>(ESSENTIAL_PACKAGES);
        ret.add(mContext.getPackageName());
        List<ComponentName> admins = mPolicyManager.getActiveAdmins();
        if (admins != null) {
            for (ComponentName admin : admins) ret.add(admin.getPackageName());
        }
        // Whatever is in charge of these on this device
        for (Intent intent : new Intent[]{
                new Intent(Settings.ACTION_SETTINGS),
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
                new Intent(Intent.ACTION_INSTALL_PACKAGE).setData(Uri.parse("content://a/a.apk"))}) {
            ComponentName component = intent.resolveActivity(mPackageManager);
            if (component != null) ret.add(component.getPackageName());
        }
        return ret;
    }

    @Override
    public ParcelFileDescriptor openApk(String packageName, int index) {
        enforceCaller();
        PackageInfo info = PackageUtil.getInstalled(mPackageManager, packageName);
        if (info == null) throw new IllegalArgumentException("Not installed");
        List<File> apks = PackageUtil.getApks(info.applicationInfo);
        if (index < 0 || index >= apks.size()) throw new IllegalArgumentException("No such APK");
        try {
            return ParcelFileDescriptor.open(apks.get(index), ParcelFileDescriptor.MODE_READ_ONLY);
        } catch (FileNotFoundException e) {
            throw new IllegalStateException("Cannot open APK");
        }
    }

    @Override
    public Bitmap loadIcon(String packageName, int size) {
        enforceCaller();
        PackageInfo info = PackageUtil.getInstalled(mPackageManager, packageName);
        if (info == null) return null;
        size = Math.max(1, Math.min(size, 256));
        Drawable icon = info.applicationInfo.loadUnbadgedIcon(mPackageManager);
        Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        icon.setBounds(0, 0, size, size);
        icon.draw(new Canvas(bitmap));
        return bitmap;
    }

    // === Removal ===
    @Override
    public String removeProfile(String operationId, String instanceId, IRebuildAuthorizer authorizer) {
        // The guard verifies the caller by itself
        return mWipeGuard.removeProfile(operationId, instanceId,
                authorizer == null ? null : authorizer::authorize).name();
    }

    private class WipeEnvironment implements WipeGuard.Environment {
        @Override
        public boolean isCallerShelterInOtherProfile() {
            return RebuildServiceImpl.this.isCallerShelterInOtherProfile();
        }

        @Override
        public boolean isSystemUser() {
            return mUserManager.isSystemUser();
        }

        @Override
        public boolean isManagedProfile() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !mUserManager.isManagedProfile()) return false;
            return RebuildServiceImpl.this.isManagedProfile();
        }

        @Override
        public boolean isProfileOwner() {
            return mPolicyManager.isProfileOwnerApp(mContext.getPackageName());
        }

        @Override
        public boolean isDeviceOwner() {
            return mPolicyManager.isDeviceOwnerApp(mContext.getPackageName());
        }

        @Override
        public boolean isOrganizationOwned() {
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    && mPolicyManager.isOrganizationOwnedDeviceWithManagedProfile();
        }

        @Override
        public boolean isWipePolicyGranted() {
            return RebuildServiceImpl.this.isWipePolicyGranted();
        }

        @Override
        public String getInstanceId() {
            return RebuildServiceImpl.this.getInstanceId();
        }

        @Override
        public String getAttemptedOperation() {
            return LocalStorageManager.getInstance().getString(LocalStorageManager.PREF_REMOVAL_ATTEMPTED_FOR);
        }

        @Override
        public boolean setAttemptedOperation(String operationId) {
            return LocalStorageManager.getInstance()
                    .setStringSync(LocalStorageManager.PREF_REMOVAL_ATTEMPTED_FOR, operationId);
        }

        @Override
        public void removeCurrentProfile() {
            long token = Binder.clearCallingIdentity();
            try {
                // Called by the owner of a managed profile, this removes that profile and nothing
                // else. No flags: external storage of the device must never be touched.
                mPolicyManager.wipeData(0);
            } finally {
                Binder.restoreCallingIdentity(token);
            }
        }
    }

    // === Restoration ===
    @Override
    public Bundle query(String packageName) {
        enforceCaller();
        PackageInfo info = PackageUtil.getInstalled(mPackageManager, packageName);
        if (info == null) return null;
        Bundle ret = new Bundle();
        ret.putLong("version_code", PackageUtil.getVersionCode(info));
        ret.putStringArrayList("signers", new ArrayList<>(PackageUtil.getSigners(info)));
        return ret;
    }

    @Override
    public PendingIntent getInstallPermissionRequest() {
        enforceCaller();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || mPackageManager.canRequestPackageInstalls()) return null;
        Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.fromParts("package", mContext.getPackageName(), null));
        return PendingIntent.getActivity(mContext, 0, intent, PendingIntent.FLAG_IMMUTABLE);
    }

    @Override
    public void install(String packageName, ParcelFileDescriptor[] apks, long[] sizes, IRebuildInstallCallback callback) {
        enforceCaller();
        sBusy.incrementAndGet();
        mInstaller.install(packageName, apks, sizes, callback, sBusy::decrementAndGet);
    }

    @Override
    public void abandonInstall(String packageName) {
        enforceCaller();
        mInstaller.abandon(packageName);
    }

    @Override
    public boolean installExisting(String packageName) {
        return attempt(() -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                // Almost always false: Shelter doesn't own the device
                && mPolicyManager.isAffiliatedUser()
                && mPolicyManager.installExistingPackage(mAdmin, packageName));
    }

    @Override
    public boolean enableSystemApp(String packageName) {
        return attempt(() -> {
            mPolicyManager.enableSystemApp(mAdmin, packageName);
            return PackageUtil.getInstalled(mPackageManager, packageName) != null;
        });
    }

    @Override
    public boolean setFrozen(String packageName, boolean frozen) {
        return attempt(() -> mPolicyManager.isApplicationHidden(mAdmin, packageName) == frozen
                || mPolicyManager.setApplicationHidden(mAdmin, packageName, frozen));
    }

    @Override
    public void applySettings(String json) {
        enforceCaller();
        long token = Binder.clearCallingIdentity();
        try {
            RebuildSettings.applyInWorkProfile(mContext, mPolicyManager, mAdmin, new JSONObject(json));
        } catch (JSONException e) {
            throw new IllegalArgumentException("Invalid settings");
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    // === Quick Reset ===
    @Override
    public void clearAppData(String packageName, IRebuildResetCallback callback) {
        enforceCaller();
        AppResetRunner.Result refusal = null;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            refusal = AppResetRunner.Result.NOT_SUPPORTED;
        } else if (getProtectedPackages().contains(packageName)) {
            refusal = AppResetRunner.Result.PROTECTED;
        } else if (PackageUtil.getInstalled(mPackageManager, packageName) == null) {
            refusal = AppResetRunner.Result.NOT_INSTALLED;
        }
        if (refusal != null) {
            notifyReset(callback, refusal);
            return;
        }

        sBusy.incrementAndGet();
        doClearAppData(packageName, (success) -> {
            if (success || !mPolicyManager.isApplicationHidden(mAdmin, packageName)) {
                finishReset(callback, success);
                return;
            }
            // Maybe it is because the app is frozen. Unfreeze it for as long as this takes, but
            // write that down first in case we are killed in between.
            setPendingRefreeze(packageName, true);
            mPolicyManager.setApplicationHidden(mAdmin, packageName, false);
            doClearAppData(packageName, (secondSuccess) -> {
                if (mPolicyManager.setApplicationHidden(mAdmin, packageName, true)) {
                    setPendingRefreeze(packageName, false);
                }
                finishReset(callback, secondSuccess);
            });
        });
    }

    private interface ClearListener {
        void onCleared(boolean success);
    }

    private void doClearAppData(String packageName, ClearListener listener) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return;
        long token = Binder.clearCallingIdentity();
        try {
            mPolicyManager.clearApplicationUserData(mAdmin, packageName,
                    Runnable::run, (pkg, success) -> listener.onCleared(success));
        } catch (RuntimeException e) {
            listener.onCleared(false);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private void finishReset(IRebuildResetCallback callback, boolean success) {
        sBusy.decrementAndGet();
        notifyReset(callback, success ? AppResetRunner.Result.SUCCESS : AppResetRunner.Result.FAILED);
    }

    private static void notifyReset(IRebuildResetCallback callback, AppResetRunner.Result result) {
        try {
            callback.onFinished(result.name());
        } catch (RemoteException e) {
            // Nobody is interested any more
        }
    }

    private synchronized void setPendingRefreeze(String packageName, boolean pending) {
        List<String> list = new ArrayList<>(Arrays.asList(
                LocalStorageManager.getInstance().getStringList(LocalStorageManager.PREF_PENDING_REFREEZE)));
        list.removeIf((it) -> it.isEmpty() || it.equals(packageName));
        if (pending) list.add(packageName);
        LocalStorageManager.getInstance().setStringSync(
                LocalStorageManager.PREF_PENDING_REFREEZE, Utility.stringJoin(",", list.toArray(new String[0])));
    }

    private void refreezeInterrupted() {
        for (String packageName : LocalStorageManager.getInstance()
                .getStringList(LocalStorageManager.PREF_PENDING_REFREEZE)) {
            if (packageName.isEmpty()) continue;
            mPolicyManager.setApplicationHidden(mAdmin, packageName, true);
            setPendingRefreeze(packageName, false);
        }
    }
}
