package net.typeblog.shelter.rebuild;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;

// What the personal side needs from Shelter inside of the work profile. All methods block.
// An IOException always means that we lost the connection and do not know the outcome.
public interface WorkProfile {
    class Identity {
        public long serial = -1;
        public String instanceId;
        public boolean profileOwner;
        public boolean managedProfile;
        public boolean unlocked;
        // False after an update from a version that did not ask for this, until the next reboot
        public boolean removable;
    }

    class Scan {
        public List<AppEntry> apps;
        // Cross-profile settings that only the work profile knows about
        public JSONObject settings;
    }

    class InstalledApp {
        public long versionCode;
        public List<String> signers;
    }

    class InstallResult {
        public boolean success;
        public String message = "";
        // Time spent in copying, as opposed to waiting for Android and the user
        public long copyMillis;
        public long systemMillis;
    }

    Identity identify() throws IOException;

    Scan scan() throws IOException;

    InputStream openApk(String packageName, int index) throws IOException;

    // NONE if the system accepted the request
    RebuildError removeProfile(String operationId, String instanceId, WipeGuard.Authorizer authorizer) throws IOException;

    // null if not installed
    InstalledApp query(String packageName) throws IOException;

    // Shows Android's own confirmation dialog when Android wants it
    InstallResult install(String packageName, List<File> apks) throws IOException;

    // For Android's installExistingPackage(), which only works in affiliated profiles
    boolean installExisting(String packageName) throws IOException;

    boolean enableSystemApp(String packageName) throws IOException;

    boolean setFrozen(String packageName, boolean frozen) throws IOException;

    void applySettings(JSONObject settings) throws IOException;
}
