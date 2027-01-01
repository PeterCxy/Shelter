package net.typeblog.shelter.rebuild;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

// A device with a personal profile and at most one work profile. Nothing in here can possibly
// affect anything real.
class FakeWorld implements RebuildPlatform {
    static final String SIGNER = "aa";

    static class FakeApp {
        final AppEntry entry = new AppEntry();
        final List<byte[]> apks = new ArrayList<>();
    }

    class FakeProfile implements WorkProfile, WipeGuard.Environment {
        final long serial = nextSerial++;
        String instanceId = UUID.randomUUID().toString();
        final Map<String, FakeApp> apps = new LinkedHashMap<>();
        final Map<String, FakeApp> availableSystemApps = new HashMap<>();
        final Set<String> frozen = new HashSet<>();
        JSONObject appliedSettings = null;
        String attempted = null;
        final WipeGuard guard = new WipeGuard(this);

        // Switches for the tests
        boolean alive = true;
        boolean profileOwner = true, managed = true, deviceOwner = false, systemUser = false;
        boolean organizationOwned = false, policyGranted = true, lieAboutPolicy = false, callerTrusted = true, unlocked = true;
        boolean dieOnRemoval = false;
        boolean ignoreRemoval = false;
        RuntimeException wipeFailure = null;
        Runnable beforeAuthorization = null;
        int dieAfterInstalls = -1;
        final Set<String> declined = new HashSet<>();
        final List<String> installed = new ArrayList<>();

        private void checkAlive() throws IOException {
            if (!alive || work != this) throw new IOException("dead");
        }

        @Override
        public Identity identify() throws IOException {
            checkAlive();
            Identity ret = new Identity();
            ret.serial = serial;
            ret.instanceId = instanceId;
            ret.profileOwner = profileOwner;
            ret.managedProfile = managed;
            ret.unlocked = unlocked;
            ret.removable = policyGranted || lieAboutPolicy;
            return ret;
        }

        @Override
        public Scan scan() throws IOException {
            checkAlive();
            Scan ret = new Scan();
            ret.apps = new ArrayList<>();
            ret.settings = new JSONObject();
            try {
                for (FakeApp app : apps.values()) {
                    AppEntry copy = AppEntry.fromJson(app.entry.toJson());
                    copy.hidden = frozen.contains(copy.packageName);
                    ret.apps.add(copy);
                }
            } catch (JSONException e) {
                throw new IOException(e);
            }
            return ret;
        }

        @Override
        public InputStream openApk(String packageName, int index) throws IOException {
            checkAlive();
            if (crashWhileStaging) throw new Error("simulated crash");
            return new ByteArrayInputStream(apps.get(packageName).apks.get(index));
        }

        @Override
        public RebuildError removeProfile(String operationId, String instance, WipeGuard.Authorizer authorizer) throws IOException {
            checkAlive();
            RebuildError ret = guard.removeProfile(operationId, instance, (op, id) -> {
                if (beforeAuthorization != null) beforeAuthorization.run();
                return authorizer.authorize(op, id);
            });
            if (dieOnRemoval) throw new IOException("killed");
            return ret;
        }

        @Override
        public InstalledApp query(String packageName) throws IOException {
            checkAlive();
            FakeApp app = apps.get(packageName);
            if (app == null) return null;
            InstalledApp ret = new InstalledApp();
            ret.signers = app.entry.signers;
            ret.versionCode = app.entry.versionCode;
            return ret;
        }

        @Override
        public InstallResult install(String packageName, List<File> files) throws IOException {
            checkAlive();
            InstallResult ret = new InstallResult();
            if (declined.contains(packageName)) {
                ret.message = "declined";
                return ret;
            }
            FakeApp original = everInstalled.get(packageName);
            // What Android would complain about
            if (files.size() != original.apks.size()) {
                ret.message = "missing split";
                return ret;
            }
            apps.put(packageName, original);
            installed.add(packageName);
            ret.success = true;
            if (installed.size() == dieAfterInstalls) {
                alive = false;
                throw new IOException("died after installing");
            }
            return ret;
        }

        @Override
        public boolean installExisting(String packageName) {
            return false;
        }

        @Override
        public boolean enableSystemApp(String packageName) throws IOException {
            checkAlive();
            if (!availableSystemApps.containsKey(packageName)) return false;
            apps.put(packageName, availableSystemApps.get(packageName));
            return true;
        }

        @Override
        public boolean setFrozen(String packageName, boolean freeze) throws IOException {
            checkAlive();
            return freeze ? frozen.add(packageName) : frozen.remove(packageName);
        }

        @Override
        public void applySettings(JSONObject settings) throws IOException {
            checkAlive();
            appliedSettings = settings;
        }

        // === WipeGuard.Environment ===
        @Override public boolean isCallerShelterInOtherProfile() { return callerTrusted; }
        @Override public boolean isSystemUser() { return systemUser; }
        @Override public boolean isManagedProfile() { return managed; }
        @Override public boolean isProfileOwner() { return profileOwner; }
        @Override public boolean isDeviceOwner() { return deviceOwner; }
        @Override public boolean isOrganizationOwned() { return organizationOwned; }
        @Override public boolean isWipePolicyGranted() { return policyGranted; }
        @Override public String getInstanceId() { return instanceId; }
        @Override public String getAttemptedOperation() { return attempted; }

        @Override
        public boolean setAttemptedOperation(String operationId) {
            attempted = operationId;
            return true;
        }

        @Override
        public void removeCurrentProfile() {
            wipes.add(serial);
            if (wipeFailure != null) throw wipeFailure;
            if (!ignoreRemoval) work = null;
        }
    }

    long nextSerial = 10;
    long now = 1000000;
    FakeProfile work = new FakeProfile();
    final List<Long> wipes = new ArrayList<>();
    final Map<String, FakeApp> personal = new HashMap<>();
    final Map<String, FakeApp> everInstalled = new HashMap<>();
    final Set<String> excluded = new HashSet<>();
    boolean provisioningAllowed = true;
    boolean crashWhileStaging = false;
    int authResets = 0;
    // Whether Shelter would open its main UI instead of the setup wizard
    boolean hasSetup = true;
    List<String> restoredAutoFreeze = null;

    static byte[] fakeApk(long seed, int size) throws IOException {
        byte[] content = new byte[size];
        new Random(seed).nextBytes(content);
        ByteArrayOutputStream os = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(os)) {
            zip.putNextEntry(new ZipEntry("AndroidManifest.xml"));
            zip.write(content);
            zip.closeEntry();
        }
        return os.toByteArray();
    }

    FakeApp addApp(String packageName, int splits, boolean system) throws IOException {
        FakeApp app = new FakeApp();
        app.entry.packageName = packageName;
        app.entry.label = packageName;
        app.entry.versionCode = 42;
        app.entry.targetSdk = 35;
        app.entry.signers = Collections.singletonList(SIGNER);
        app.entry.system = system;
        app.entry.splitCount = splits;
        app.entry.readable = true;
        List<Long> sizes = new ArrayList<>();
        for (int i = 0; i <= splits; i++) {
            byte[] apk = fakeApk(packageName.hashCode() + i, 2000);
            app.apks.add(apk);
            sizes.add((long) apk.length);
        }
        app.entry.apkSizes = sizes;
        work.apps.put(packageName, app);
        everInstalled.put(packageName, app);
        return app;
    }

    void addPersonal(String packageName) {
        personal.put(packageName, everInstalled.get(packageName));
    }

    // What happens when the user goes through Android's setup
    FakeProfile createProfile(String... defaultSystemApps) {
        FakeProfile profile = new FakeProfile();
        for (String app : defaultSystemApps) profile.apps.put(app, everInstalled.get(app));
        for (FakeApp app : everInstalled.values()) {
            if (app.entry.system) profile.availableSystemApps.put(app.entry.packageName, app);
        }
        work = profile;
        return profile;
    }

    // === RebuildPlatform ===
    @Override
    public boolean isProfilePresent(long serial) {
        return work != null && work.serial == serial;
    }

    @Override
    public boolean isShelterProfileAvailable() {
        return work != null;
    }

    @Override
    public boolean isProvisioningAllowed() {
        return provisioningAllowed && work == null;
    }

    @Override
    public RestorePlanner.PersonalApp getPersonalApp(String packageName) {
        FakeApp app = personal.get(packageName);
        return app == null ? null : new RestorePlanner.PersonalApp(app.entry.signers, app.entry.versionCode);
    }

    @Override
    public List<File> getPersonalApks(String packageName) {
        List<File> ret = new ArrayList<>();
        for (byte[] ignored : personal.get(packageName).apks) ret.add(new File("/fake.apk"));
        return ret;
    }

    @Override
    public boolean matchesArchive(File baseApk, AppEntry app) {
        return baseApk.exists();
    }

    @Override
    public void onProfileRemoved() {
        hasSetup = false;
        resetAuthentication();
    }

    @Override
    public void onProfileAvailable() {
        hasSetup = true;
    }

    @Override
    public void resetAuthentication() {
        authResets++;
    }

    @Override
    public void captureSettings(JSONObject settings) throws JSONException {
        settings.put("auto_freeze_service", true);
    }

    @Override
    public void restoreSettings(JSONObject settings, List<String> presentPackages) {
        restoredAutoFreeze = presentPackages;
    }

    @Override
    public boolean isExcluded(String packageName) {
        return excluded.contains(packageName);
    }

    @Override
    public long wallClock() {
        return now += 10;
    }

    @Override
    public long elapsed() {
        return now += 10;
    }
}
