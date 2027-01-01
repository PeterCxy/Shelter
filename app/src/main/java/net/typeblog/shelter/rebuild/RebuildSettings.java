package net.typeblog.shelter.rebuild;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.os.Build;

import net.typeblog.shelter.util.LocalStorageManager;
import net.typeblog.shelter.util.SettingsManager;
import net.typeblog.shelter.util.Utility;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

// Which of Shelter's settings are carried over to a new profile. This is a list of what to
// include on purpose: the authentication key and setup flags must never end up in a snapshot.
public class RebuildSettings {
    private static final String[] BOOLEANS = {
            LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER,
            LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING,
            LocalStorageManager.PREF_DONT_FREEZE_FOREGROUND,
            LocalStorageManager.PREF_AUTO_FREEZE_SERVICE,
            LocalStorageManager.PREF_PAYMENT_STUB
    };
    // The ones that the work profile needs to know about, see SettingsManager
    private static final String[] WORK_PROFILE_BOOLEANS = {
            LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER,
            LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING,
            LocalStorageManager.PREF_DONT_FREEZE_FOREGROUND
    };
    private static final String KEY_WIDGET_PROVIDERS = "cross_profile_widget_providers";
    private static final String KEY_CROSS_PROFILE_PACKAGES = "cross_profile_packages";

    private RebuildSettings() {}

    public static JSONObject captureInWorkProfile(DevicePolicyManager dpm, ComponentName admin) throws JSONException {
        JSONObject ret = new JSONObject();
        ret.put(KEY_WIDGET_PROVIDERS, new JSONArray(dpm.getCrossProfileWidgetProviders(admin)));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ret.put(KEY_CROSS_PROFILE_PACKAGES, new JSONArray(dpm.getCrossProfilePackages(admin)));
        }
        return ret;
    }

    public static void applyInWorkProfile(Context context, DevicePolicyManager dpm, ComponentName admin,
                                          JSONObject settings) throws JSONException {
        LocalStorageManager storage = LocalStorageManager.getInstance();
        for (String key : WORK_PROFILE_BOOLEANS) {
            if (settings.has(key)) storage.setBoolean(key, settings.getBoolean(key));
        }
        if (settings.has(LocalStorageManager.PREF_AUTO_FREEZE_DELAY)) {
            storage.setInt(LocalStorageManager.PREF_AUTO_FREEZE_DELAY,
                    settings.getInt(LocalStorageManager.PREF_AUTO_FREEZE_DELAY));
        }
        SettingsManager.getInstance().applyAll();
        Utility.enforceWorkProfilePolicies(context);

        for (String pkg : JsonUtil.toStringList(settings.optJSONArray(KEY_WIDGET_PROVIDERS))) {
            dpm.addCrossProfileWidgetProvider(admin, pkg);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && settings.has(KEY_CROSS_PROFILE_PACKAGES)) {
            Set<String> packages = new HashSet<>(dpm.getCrossProfilePackages(admin));
            packages.addAll(JsonUtil.toStringList(settings.getJSONArray(KEY_CROSS_PROFILE_PACKAGES)));
            dpm.setCrossProfilePackages(admin, packages);
        }
    }

    public static void captureInPersonalProfile(JSONObject settings) throws JSONException {
        LocalStorageManager storage = LocalStorageManager.getInstance();
        for (String key : BOOLEANS) settings.put(key, storage.getBoolean(key));
        settings.put(LocalStorageManager.PREF_AUTO_FREEZE_DELAY, SettingsManager.getInstance().getAutoFreezeDelay());
        settings.put(LocalStorageManager.PREF_AUTO_FREEZE_LIST_WORK_PROFILE,
                new JSONArray(getList(LocalStorageManager.PREF_AUTO_FREEZE_LIST_WORK_PROFILE)));
    }

    public static void applyInPersonalProfile(JSONObject settings, List<String> presentPackages) throws JSONException {
        LocalStorageManager storage = LocalStorageManager.getInstance();
        // All the other settings here are not affected by the removal of a profile. This list is:
        // the main UI drops everything from it that is not installed at the moment.
        Set<String> list = new LinkedHashSet<>(getList(LocalStorageManager.PREF_AUTO_FREEZE_LIST_WORK_PROFILE));
        for (String pkg : JsonUtil.toStringList(
                settings.optJSONArray(LocalStorageManager.PREF_AUTO_FREEZE_LIST_WORK_PROFILE))) {
            if (presentPackages.contains(pkg)) list.add(pkg);
        }
        storage.setStringList(LocalStorageManager.PREF_AUTO_FREEZE_LIST_WORK_PROFILE, list.toArray(new String[0]));
    }

    public static Set<String> getList(String pref) {
        Set<String> ret = new LinkedHashSet<>(Arrays.asList(LocalStorageManager.getInstance().getStringList(pref)));
        ret.remove("");
        return ret;
    }
}
