package net.typeblog.shelter.rebuild;

import java.util.Collection;
import java.util.List;

// Decides how each application can be brought back. Pure logic without side effects.
public class RestorePlanner {
    // An application as seen by Shelter in the personal profile
    public static class PersonalApp {
        public final List<String> signers;
        public final long versionCode;

        public PersonalApp(List<String> signers, long versionCode) {
            this.signers = signers;
            this.versionCode = versionCode;
        }
    }

    // Installing something copies it again, and we don't want to fill up the disk completely
    private static final long STORAGE_MARGIN = 64L * 1024 * 1024;

    private final int mSdk;

    public RestorePlanner(int sdk) {
        mSdk = sdk;
    }

    // See MIN_INSTALLABLE_TARGET_SDK in Android's PackageManagerService
    private int minInstallableTargetSdk() {
        if (mSdk >= 35) return 24;
        if (mSdk == 34) return 23;
        return 0;
    }

    public void plan(AppEntry app, PersonalApp personal) {
        app.inPersonalProfile = personal != null;
        app.reason = AppEntry.Reason.NONE;
        if (app.system) {
            app.strategy = AppEntry.Strategy.SYSTEM_APP;
            return;
        }

        app.strategy = AppEntry.Strategy.MANUAL;
        if (app.signers.isEmpty()) {
            app.reason = AppEntry.Reason.SIGNATURE_UNKNOWN;
        } else if (app.targetSdk < minInstallableTargetSdk()) {
            app.reason = AppEntry.Reason.TARGET_SDK_TOO_OLD;
        } else if (personal != null) {
            // Android keeps a single copy of each package for all users, so if it is there,
            // the version is the same and neither profile can have a different signature.
            // Verify anyway: nothing else could be installed next to it.
            if (app.hasSameSigners(personal.signers)) {
                app.strategy = AppEntry.Strategy.CLONE_PERSONAL;
            } else {
                app.reason = AppEntry.Reason.SIGNATURE_MISMATCH;
            }
        } else if (!app.readable || app.apkSizes.isEmpty() || app.apkSizes.contains(0L)) {
            app.reason = AppEntry.Reason.APK_NOT_READABLE;
        } else if (app.apkSizes.size() != app.splitCount + 1) {
            app.reason = AppEntry.Reason.SPLITS_INCOMPLETE;
        } else {
            app.strategy = AppEntry.Strategy.STAGED_APK;
        }
    }

    // What the staged copies will occupy
    public static long stagingSize(Collection<AppEntry> apps) {
        long ret = 0;
        for (AppEntry app : apps) {
            if (app.selected && app.strategy == AppEntry.Strategy.STAGED_APK) ret += app.totalApkSize();
        }
        return ret;
    }

    // What must be free before we begin: all of the staged copies, and enough to install the
    // largest application from them.
    public static long requiredSpace(Collection<AppEntry> apps) {
        long largest = 0;
        for (AppEntry app : apps) {
            if (app.selected && !app.system) largest = Math.max(largest, app.totalApkSize());
        }
        return stagingSize(apps) + largest + STORAGE_MARGIN;
    }
}
