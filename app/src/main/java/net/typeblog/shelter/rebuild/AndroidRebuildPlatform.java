package net.typeblog.shelter.rebuild;

import android.app.admin.DevicePolicyManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.os.UserHandle;
import android.os.UserManager;

import net.typeblog.shelter.ui.DummyActivity;
import net.typeblog.shelter.util.AuthenticationUtility;
import net.typeblog.shelter.util.LocalStorageManager;
import net.typeblog.shelter.util.Utility;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

class AndroidRebuildPlatform implements RebuildPlatform {
    private final Context mContext;
    private final PackageManager mPackageManager;
    private final UserManager mUserManager;

    AndroidRebuildPlatform(Context context) {
        mContext = context;
        mPackageManager = context.getPackageManager();
        mUserManager = context.getSystemService(UserManager.class);
    }

    private UserHandle findProfile(long serial) {
        if (serial < 0) return null;
        for (UserHandle handle : mUserManager.getUserProfiles()) {
            if (mUserManager.getSerialNumberForUser(handle) == serial) return handle;
        }
        return null;
    }

    @Override
    public boolean isProfilePresent(long serial) {
        return findProfile(serial) != null;
    }

    // Paused by the user, or not unlocked yet after a reboot
    boolean isAnyProfilePaused() {
        for (UserHandle handle : mUserManager.getUserProfiles()) {
            if (mUserManager.isQuietModeEnabled(handle)) return true;
        }
        return false;
    }

    @Override
    public boolean isShelterProfileAvailable() {
        // NOT Utility.isWorkProfileAvailable(), because that one changes the setup flags
        try {
            Utility.transferIntentToProfileUnsigned(mContext, new Intent(DummyActivity.TRY_START_SERVICE));
            return true;
        } catch (IllegalStateException e) {
            return false;
        }
    }

    @Override
    public boolean isProvisioningAllowed() {
        return mContext.getSystemService(DevicePolicyManager.class)
                .isProvisioningAllowed(DevicePolicyManager.ACTION_PROVISION_MANAGED_PROFILE);
    }

    @Override
    public RestorePlanner.PersonalApp getPersonalApp(String packageName) {
        PackageInfo info = PackageUtil.getInstalled(mPackageManager, packageName);
        if (info == null || getPersonalApks(packageName).isEmpty()) return null;
        return new RestorePlanner.PersonalApp(PackageUtil.getSigners(info), PackageUtil.getVersionCode(info));
    }

    @Override
    public List<File> getPersonalApks(String packageName) {
        PackageInfo info = PackageUtil.getInstalled(mPackageManager, packageName);
        if (info == null) return new ArrayList<>();
        List<File> ret = PackageUtil.getApks(info.applicationInfo);
        for (File apk : ret) {
            if (!apk.canRead() || apk.length() == 0) return new ArrayList<>();
        }
        int splits = info.splitNames == null ? 0 : info.splitNames.length;
        return ret.size() == splits + 1 ? ret : new ArrayList<>();
    }

    @Override
    public boolean matchesArchive(File baseApk, AppEntry app) {
        PackageInfo info = mPackageManager.getPackageArchiveInfo(baseApk.getPath(), PackageUtil.signatureFlags());
        if (info == null || !app.packageName.equals(info.packageName)
                || PackageUtil.getVersionCode(info) != app.versionCode) {
            return false;
        }
        List<String> signers = PackageUtil.getSigners(info);
        // Some versions of Android can't extract newer signature schemes from archives. That it is
        // an exact copy has been verified already, and Android verifies signatures on installation.
        return signers.isEmpty() || app.hasSameSigners(signers);
    }

    @Override
    public void onProfileRemoved() {
        LocalStorageManager.getInstance().setBoolean(LocalStorageManager.PREF_HAS_SETUP, false);
        LocalStorageManager.getInstance().setBoolean(LocalStorageManager.PREF_IS_SETTING_UP, false);
        resetAuthentication();
    }

    @Override
    public void onProfileAvailable() {
        LocalStorageManager.getInstance().setBoolean(LocalStorageManager.PREF_HAS_SETUP, true);
        LocalStorageManager.getInstance().setBoolean(LocalStorageManager.PREF_IS_SETTING_UP, false);
    }

    @Override
    public void resetAuthentication() {
        AuthenticationUtility.reset();
    }

    @Override
    public void captureSettings(JSONObject settings) throws JSONException {
        RebuildSettings.captureInPersonalProfile(settings);
    }

    @Override
    public void restoreSettings(JSONObject settings, List<String> presentPackages) throws JSONException {
        RebuildSettings.applyInPersonalProfile(settings, presentPackages);
    }

    @Override
    public boolean isExcluded(String packageName) {
        return RebuildSettings.getList(LocalStorageManager.PREF_REBUILD_EXCLUDED_APPS).contains(packageName);
    }

    @Override
    public long wallClock() {
        return System.currentTimeMillis();
    }

    @Override
    public long elapsed() {
        return SystemClock.elapsedRealtime();
    }
}
