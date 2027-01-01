package net.typeblog.shelter.rebuild;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.List;

// What the rebuild engine needs to know about, or do in, the personal profile.
public interface RebuildPlatform {
    // Whether a user with this serial number is still part of our profile group
    boolean isProfilePresent(long serial);

    // Whether Shelter can be reached in any work profile
    boolean isShelterProfileAvailable();

    boolean isProvisioningAllowed();

    // null if not installed in the personal profile
    RestorePlanner.PersonalApp getPersonalApp(String packageName);

    // Base APK first. Empty if not installed.
    List<File> getPersonalApks(String packageName);

    // Whether this archive really is the given application
    boolean matchesArchive(File baseApk, AppEntry app);

    // Forget about everything that belonged to the profile that was removed
    void onProfileRemoved();

    // There is a profile again, so the normal setup must not be offered any more
    void onProfileAvailable();

    // Called right before a new profile is going to be created
    void resetAuthentication();

    // Settings stored in the personal profile, merged into the ones from the work profile
    void captureSettings(JSONObject settings) throws JSONException;

    void restoreSettings(JSONObject settings, List<String> presentPackages) throws JSONException;

    // Applications the user doesn't want to be included in rebuilds
    boolean isExcluded(String packageName);

    long wallClock();

    // Monotonic
    long elapsed();
}
