package net.typeblog.shelter.rebuild;

import android.annotation.SuppressLint;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

// Differences of PackageManager between Android versions
public class PackageUtil {
    private PackageUtil() {}

    @SuppressWarnings("deprecation")
    @SuppressLint("PackageManagerGetSignatures")
    public static int signatureFlags() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
    }

    // SHA-256 digests of the current signing certificates
    @SuppressWarnings("deprecation")
    public static List<String> getSigners(PackageInfo info) {
        Signature[] signatures = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            if (info.signingInfo != null) signatures = info.signingInfo.getApkContentsSigners();
        } else {
            signatures = info.signatures;
        }
        List<String> ret = new ArrayList<>();
        if (signatures != null) {
            for (Signature s : signatures) ret.add(JsonUtil.hex(JsonUtil.sha256().digest(s.toByteArray())));
        }
        return ret;
    }

    @SuppressWarnings("deprecation")
    public static long getVersionCode(PackageInfo info) {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? info.getLongVersionCode() : info.versionCode;
    }

    public static List<File> getApks(ApplicationInfo info) {
        List<File> ret = new ArrayList<>();
        if (info.sourceDir == null) return ret;
        ret.add(new File(info.sourceDir));
        if (info.splitSourceDirs != null) {
            for (String split : info.splitSourceDirs) ret.add(new File(split));
        }
        return ret;
    }

    // Also finds frozen applications. null if not installed for the current user.
    public static PackageInfo getInstalled(PackageManager pm, String packageName) {
        try {
            PackageInfo info = pm.getPackageInfo(packageName,
                    signatureFlags() | PackageManager.MATCH_UNINSTALLED_PACKAGES);
            return info.applicationInfo != null
                    && (info.applicationInfo.flags & ApplicationInfo.FLAG_INSTALLED) != 0 ? info : null;
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
    }
}
