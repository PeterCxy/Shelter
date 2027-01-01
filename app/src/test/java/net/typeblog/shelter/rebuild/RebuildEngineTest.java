package net.typeblog.shelter.rebuild;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.List;

public class RebuildEngineTest {
    @Rule
    public TemporaryFolder mFolder = new TemporaryFolder();

    private FakeWorld mWorld;
    private File mDir;
    private long mFreeSpace = Long.MAX_VALUE;
    private RebuildEngine mEngine;
    private ApkStagingManager mStaging;
    private RebuildStateStore mStore;

    @Before
    public void setUp() throws Exception {
        mWorld = new FakeWorld();
        mDir = mFolder.newFolder("rebuild");
        restartProcess();
    }

    // Everything in memory is gone, files are not
    private void restartProcess() {
        mStore = new RebuildStateStore(mDir);
        mStaging = new ApkStagingManager(new File(mDir, "staging")) {
            @Override
            public long getFreeSpace() {
                return mFreeSpace;
            }
        };
        mEngine = new RebuildEngine(mWorld, mStore, mStaging, new RestorePlanner(35), () -> {});
        assertTrue(mEngine.load());
    }

    private RebuildState state() {
        return mEngine.getOperation().state;
    }

    private void prepare() throws Exception {
        mEngine.prepare(mWorld.work, new RebuildOptions());
        assertEquals(RebuildState.AWAITING_CONFIRMATION, state());
    }

    private void confirm() throws Exception {
        mEngine.confirmRemoval(mWorld.work, mEngine.getOperation().id, true);
    }

    private void provision(String... defaultApps) throws Exception {
        mEngine.reconcile();
        assertEquals(RebuildState.AWAITING_PROVISIONING, state());
        mEngine.beginProvisioning();
        mWorld.createProfile(defaultApps);
        mEngine.onProvisioningResult(true);
        assertEquals(RebuildState.WAITING_FOR_PROFILE_READY, state());
    }

    private void rebuild(String... defaultApps) throws Exception {
        prepare();
        confirm();
        provision(defaultApps);
        mEngine.restore(mWorld.work);
    }

    private void assertError(RebuildError expected, Step step) throws Exception {
        try {
            step.run();
            fail("Expected " + expected);
        } catch (RebuildEngine.RebuildException e) {
            assertEquals(expected, e.error);
        }
    }

    private interface Step {
        void run() throws Exception;
    }

    private AppEntry.Status status(String packageName) {
        return mEngine.getOperation().findApp(packageName).status;
    }

    private boolean hasStagedFiles() {
        return mStaging.getUsedSpace() > 0 && new File(mDir, "staging").listFiles().length > 0;
    }

    // === Complete rebuilds ===
    @Test
    public void emptyProfile() throws Exception {
        rebuild();
        assertEquals(RebuildState.COMPLETED, state());
        assertEquals(1, mWorld.wipes.size());
    }

    @Test
    public void workOnlySplitAppIsStagedAndRestored() throws Exception {
        mWorld.addApp("a.split", 3, false);
        prepare();
        AppEntry app = mEngine.getOperation().findApp("a.split");
        assertEquals(AppEntry.Strategy.STAGED_APK, app.strategy);
        assertEquals(4, app.staged.size());
        confirm();
        provision();
        mEngine.restore(mWorld.work);
        assertEquals(RebuildState.COMPLETED, state());
        assertEquals(AppEntry.Status.RESTORED, status("a.split"));
        // No leftovers
        assertFalse(hasStagedFiles());
    }

    @Test
    public void appInBothProfilesIsNotCopied() throws Exception {
        mWorld.addApp("a.both", 0, false);
        mWorld.addPersonal("a.both");
        prepare();
        assertEquals(AppEntry.Strategy.CLONE_PERSONAL, mEngine.getOperation().findApp("a.both").strategy);
        assertFalse(hasStagedFiles());
        confirm();
        provision();
        mEngine.restore(mWorld.work);
        assertEquals(RebuildState.COMPLETED, state());
    }

    @Test
    public void manyApps() throws Exception {
        for (int i = 0; i < 60; i++) {
            mWorld.addApp("a.app" + i, i % 3, false);
            if (i % 2 == 0) mWorld.addPersonal("a.app" + i);
        }
        rebuild();
        assertEquals(RebuildState.COMPLETED, state());
        assertEquals(60, mEngine.getOperation().countStatus(AppEntry.Status.RESTORED));
        assertEquals(60, mWorld.work.apps.size());
    }

    @Test
    public void frozenStateAndSettingsAreRestored() throws Exception {
        mWorld.addApp("a.frozen", 0, false);
        mWorld.addApp("a.normal", 0, false);
        mWorld.work.frozen.add("a.frozen");
        rebuild();
        assertEquals(Collections.singleton("a.frozen"), mWorld.work.frozen);
        assertTrue(mWorld.work.appliedSettings.getBoolean("auto_freeze_service"));
        assertEquals(2, mWorld.restoredAutoFreeze.size());
        assertTrue(mEngine.getOperation().settingsRestored);
    }

    @Test
    public void systemAppsAreEnabledOnlyIfMissing() throws Exception {
        mWorld.addApp("sys.default", 0, true);
        mWorld.addApp("sys.extra", 0, true);
        rebuild("sys.default");
        assertEquals(AppEntry.Status.ALREADY_PRESENT, status("sys.default"));
        assertEquals(AppEntry.Status.RESTORED, status("sys.extra"));
        assertTrue(mWorld.work.installed.isEmpty());
    }

    @Test
    public void excludedAppsAreSkippedButNotForgotten() throws Exception {
        mWorld.addApp("a.excluded", 0, false);
        mWorld.excluded.add("a.excluded");
        rebuild();
        assertEquals(AppEntry.Status.SKIPPED, status("a.excluded"));
        assertFalse(mWorld.work.apps.containsKey("a.excluded"));
        assertEquals(RebuildState.COMPLETED, state());
    }

    @Test
    public void repeatedRebuilds() throws Exception {
        mWorld.addApp("a.app", 1, false);
        for (int i = 1; i <= 3; i++) {
            rebuild();
            assertEquals(RebuildState.COMPLETED, state());
            assertEquals(i, mWorld.wipes.size());
            assertTrue(mWorld.work.apps.containsKey("a.app"));
            mEngine.clear();
        }
        // Never the same one twice
        assertEquals(3, new java.util.HashSet<>(mWorld.wipes).size());
        assertEquals(3, mStore.loadHistory().length());
    }

    // === Preparation ===
    @Test
    public void insufficientStorage() throws Exception {
        mWorld.addApp("a.app", 0, false);
        mFreeSpace = 1000;
        assertError(RebuildError.INSUFFICIENT_STORAGE, this::prepare);
        assertEquals(RebuildState.FAILED, state());
        assertNotNull(mWorld.work);
        assertFalse(hasStagedFiles());
    }

    @Test
    public void unreadableApkNeedsAcceptance() throws Exception {
        mWorld.addApp("a.locked", 0, false).entry.readable = false;
        prepare();
        assertEquals(1, mEngine.getUnrestorableApps().size());
        assertError(RebuildError.PARTIAL_RESTORE_NOT_ACCEPTED,
                () -> mEngine.confirmRemoval(mWorld.work, mEngine.getOperation().id, false));
        assertTrue(mWorld.wipes.isEmpty());
        confirm();
        provision();
        mEngine.restore(mWorld.work);
        assertEquals(RebuildState.PARTIALLY_COMPLETED, state());
        assertEquals(AppEntry.Status.NEEDS_MANUAL_INSTALL, status("a.locked"));
        // The user has installed it
        mWorld.work.apps.put("a.locked", mWorld.everInstalled.get("a.locked"));
        mEngine.restore(mWorld.work);
        assertEquals(RebuildState.COMPLETED, state());
    }

    @Test
    public void discardingPartialResultKeepsHistory() throws Exception {
        mWorld.addApp("a.locked", 0, false).entry.readable = false;
        rebuild();
        mEngine.discard();
        assertNull(mEngine.getOperation());
        assertEquals("PARTIALLY_COMPLETED", mStore.loadHistory().getJSONObject(0).getString("state"));
    }

    @Test
    public void truncatedCopyFailsPreparation() throws Exception {
        FakeWorld.FakeApp app = mWorld.addApp("a.app", 0, false);
        app.apks.set(0, new byte[10]);
        assertError(RebuildError.STAGING_FAILED, this::prepare);
        assertTrue(mWorld.wipes.isEmpty());
    }

    @Test
    public void notAnArchiveFailsPreparation() throws Exception {
        FakeWorld.FakeApp app = mWorld.addApp("a.app", 0, false);
        app.apks.set(0, new byte[app.entry.apkSizes.get(0).intValue()]);
        assertError(RebuildError.SNAPSHOT_DAMAGED, this::prepare);
    }

    @Test
    public void cancelDuringPreparationLeavesNothingBehind() throws Exception {
        mWorld.addApp("a.app", 0, false);
        mEngine = new RebuildEngine(mWorld, mStore, mStaging, new RestorePlanner(35), () -> {
            if (mEngine.getOperation().state == RebuildState.STAGING_APPLICATIONS) mEngine.requestCancel();
        });
        mEngine.prepare(mWorld.work, new RebuildOptions());
        assertEquals(RebuildState.CANCELLED, state());
        assertFalse(hasStagedFiles());
        assertNotNull(mWorld.work);
    }

    @Test
    public void crashDuringPreparationCanBeResumed() throws Exception {
        mWorld.addApp("a.app", 0, false);
        mWorld.crashWhileStaging = true;
        try {
            mEngine.prepare(mWorld.work, new RebuildOptions());
            fail();
        } catch (Error | RebuildEngine.RebuildException e) {
            // expected
        }
        // Simulate that we never got to handle it
        RebuildOperation op = mEngine.getOperation();
        op.state = RebuildState.STAGING_APPLICATIONS;
        mStore.save(op);
        mWorld.crashWhileStaging = false;
        restartProcess();
        mEngine.reconcile();
        assertEquals(RebuildState.STAGING_APPLICATIONS, state());
        assertError(RebuildError.NOT_CONFIRMABLE, this::confirm);
        prepare();
        assertEquals(op.id, mEngine.getOperation().id);
        assertTrue(mWorld.wipes.isEmpty());
    }

    @Test
    public void goodCopiesAreReused() throws Exception {
        mWorld.addApp("a.app", 1, false);
        prepare();
        File file = mStaging.getFiles(mEngine.getOperation().id, mEngine.getOperation().apps.get(0)).get(0);
        assertTrue(file.setLastModified(1000));
        restartProcess();
        prepare();
        assertEquals(1000, file.lastModified());
    }

    @Test
    public void duplicateRequests() throws Exception {
        prepare();
        String id = mEngine.getOperation().id;
        confirm();
        assertError(RebuildError.ALREADY_RUNNING, this::prepare);
        assertError(RebuildError.NOT_CONFIRMABLE, () -> mEngine.confirmRemoval(mWorld.work, id, true));
        assertEquals(1, mWorld.wipes.size());
    }

    @Test
    public void dryRunCanNeverBeConfirmed() throws Exception {
        mWorld.addApp("a.app", 0, false);
        RebuildOptions options = new RebuildOptions();
        options.dryRun = true;
        mEngine.prepare(mWorld.work, options);
        assertError(RebuildError.DRY_RUN, this::confirm);
        restartProcess();
        assertError(RebuildError.DRY_RUN, this::confirm);
        assertTrue(mWorld.wipes.isEmpty());
    }

    @Test
    public void foreignProfileIsRefused() throws Exception {
        mWorld.work.profileOwner = false;
        assertError(RebuildError.NOT_A_SHELTER_PROFILE, this::prepare);
        assertNull(mEngine.getOperation());
    }

    // === Right before removal ===
    private void assertNotConfirmable(RebuildError error) throws Exception {
        assertError(error, this::confirm);
        assertTrue(mWorld.wipes.isEmpty());
        assertEquals(RebuildState.AWAITING_CONFIRMATION, state());
    }

    @Test
    public void stagedFileCorruptedAfterPreparation() throws Exception {
        mWorld.addApp("a.app", 1, false);
        prepare();
        File file = mStaging.getFiles(mEngine.getOperation().id, mEngine.getOperation().apps.get(0)).get(1);
        long size = file.length();
        try (FileOutputStream os = new FileOutputStream(file)) {
            os.write(new byte[(int) size]);
        }
        assertNotConfirmable(RebuildError.SNAPSHOT_DAMAGED);
    }

    @Test
    public void stagedFileMissing() throws Exception {
        mWorld.addApp("a.app", 1, false);
        prepare();
        assertTrue(mStaging.getFiles(mEngine.getOperation().id, mEngine.getOperation().apps.get(0)).get(1).delete());
        assertNotConfirmable(RebuildError.SNAPSHOT_DAMAGED);
    }

    @Test
    public void personalAppUninstalledAfterPreparation() throws Exception {
        mWorld.addApp("a.app", 0, false);
        mWorld.addPersonal("a.app");
        prepare();
        mWorld.personal.clear();
        assertNotConfirmable(RebuildError.SNAPSHOT_DAMAGED);
    }

    @Test
    public void newAppInstalledAfterPreparation() throws Exception {
        prepare();
        mWorld.addApp("a.new", 0, false);
        assertNotConfirmable(RebuildError.SNAPSHOT_OUTDATED);
    }

    @Test
    public void profileReplacedAfterPreparation() throws Exception {
        prepare();
        mWorld.createProfile();
        assertNotConfirmable(RebuildError.WRONG_PROFILE);
    }

    @Test
    public void nothingIsWipedIfStateCannotBeSaved() throws Exception {
        prepare();
        // A non-empty directory in place of the temporary file
        assertTrue(new File(mDir, "operation.json.tmp/x").mkdirs());
        assertNotConfirmable(RebuildError.STATE_NOT_SAVED);
    }

    @Test
    public void waitingForAndroidIsMeasured() throws Exception {
        prepare();
        confirm();
        mWorld.now += 5000;
        mEngine.reconcile();
        mEngine.beginProvisioning();
        mWorld.createProfile();
        mWorld.now += 7000;
        // Noticed by polling before Android tells us about the result
        mEngine.reconcile();
        mEngine.onProvisioningResult(true);
        mEngine.restore(mWorld.work);
        long removal = mEngine.getOperation().timings.get(RebuildOperation.TIME_REMOVAL);
        long provisioning = mEngine.getOperation().timings.get(RebuildOperation.TIME_PROVISIONING);
        assertTrue("" + removal, removal >= 5000 && removal < 6000);
        assertTrue("" + provisioning, provisioning >= 7000 && provisioning < 8000);
    }

    @Test
    public void missingPolicyIsFixedByReboot() throws Exception {
        prepare();
        mWorld.work.policyGranted = false;
        assertNotConfirmable(RebuildError.WIPE_POLICY_NOT_GRANTED);
        restartProcess();
        mWorld.work.policyGranted = true;
        confirm();
        assertEquals(1, mWorld.wipes.size());
    }

    // === Removal ===
    @Test
    public void refusalByGuardRequiresRecovery() throws Exception {
        prepare();
        mWorld.work.policyGranted = false;
        mWorld.work.lieAboutPolicy = true;
        confirm();
        assertEquals(RebuildState.RECOVERY_REQUIRED, state());
        assertEquals(RebuildError.WIPE_POLICY_NOT_GRANTED, mEngine.getOperation().error);
        assertTrue(mWorld.wipes.isEmpty());
        // The user removes it by themselves, and we go on from there
        mWorld.work = null;
        provision();
        mEngine.restore(mWorld.work);
        assertEquals(RebuildState.COMPLETED, state());
    }

    @Test
    public void connectionLostDuringRemovalIsNormal() throws Exception {
        prepare();
        mWorld.work.dieOnRemoval = true;
        confirm();
        assertEquals(RebuildState.WAITING_FOR_REMOVAL, state());
        mEngine.reconcile();
        assertEquals(RebuildState.AWAITING_PROVISIONING, state());
    }

    @Test
    public void removalIsNeverRepeated() throws Exception {
        prepare();
        String id = mEngine.getOperation().id;
        mWorld.work.ignoreRemoval = true;
        confirm();
        for (int i = 0; i < 5; i++) {
            restartProcess();
            mEngine.reconcile();
            assertEquals(RebuildState.WAITING_FOR_REMOVAL, state());
        }
        mWorld.now += RebuildEngine.REMOVAL_TIMEOUT;
        mEngine.reconcile();
        assertEquals(RebuildState.RECOVERY_REQUIRED, state());
        assertError(RebuildError.NOT_CONFIRMABLE, () -> mEngine.confirmRemoval(mWorld.work, id, true));
        assertEquals(1, mWorld.wipes.size());
        // It is still possible to give up, and the profile stays
        mEngine.discard();
        assertEquals(RebuildState.CANCELLED, state());
        assertNotNull(mWorld.work);
    }

    @Test
    public void crashBetweenConsentAndRemoval() throws Exception {
        prepare();
        mEngine.getOperation().state = RebuildState.REMOVAL_REQUESTED;
        mStore.save(mEngine.getOperation());
        restartProcess();
        mWorld.now += RebuildEngine.REMOVAL_TIMEOUT;
        mEngine.reconcile();
        assertEquals(RebuildState.RECOVERY_REQUIRED, state());
        assertTrue(mWorld.wipes.isEmpty());
    }

    @Test
    public void authorizationOnlyWorksOnceAndOnlyDuringConfirmation() throws Exception {
        prepare();
        WipeGuard.Authorizer[] leaked = new WipeGuard.Authorizer[1];
        FakeWorld.FakeProfile old = mWorld.work;
        WorkProfile spy = new DelegatingWorkProfile(old) {
            @Override
            public RebuildError removeProfile(String op, String instance, WipeGuard.Authorizer authorizer) throws IOException {
                leaked[0] = authorizer;
                return super.removeProfile(op, instance, authorizer);
            }
        };
        RebuildOperation op = mEngine.getOperation();
        mEngine.confirmRemoval(spy, op.id, true);
        assertFalse(leaked[0].authorize(op.id, op.oldInstanceId));
        // A delayed request hitting the new profile
        provision();
        assertEquals(RebuildError.WRONG_PROFILE,
                mWorld.work.guard.removeProfile(op.id, op.oldInstanceId, leaked[0]));
        assertEquals(RebuildError.NOT_AUTHORIZED_BY_PERSONAL_PROFILE,
                mWorld.work.guard.removeProfile(op.id, mWorld.work.instanceId, leaked[0]));
        assertEquals(1, mWorld.wipes.size());
    }

    // === After removal ===
    @Test
    public void snapshotSurvivesCrashAfterRemoval() throws Exception {
        mWorld.addApp("a.app", 2, false);
        prepare();
        confirm();
        restartProcess();
        provision();
        restartProcess();
        mEngine.restore(mWorld.work);
        assertEquals(RebuildState.COMPLETED, state());
        assertTrue(mWorld.work.apps.containsKey("a.app"));
    }

    @Test
    public void staleSetupStateIsReset() throws Exception {
        prepare();
        confirm();
        assertEquals(0, mWorld.authResets);
        mEngine.reconcile();
        assertFalse(mWorld.hasSetup);
        int resets = mWorld.authResets;
        assertTrue(resets > 0);
        provision();
        // Once again right before provisioning, but never with a new profile in place
        assertEquals(resets + 1, mWorld.authResets);
        mEngine.reconcile();
        mEngine.restore(mWorld.work);
        assertEquals(resets + 1, mWorld.authResets);
        assertTrue(mWorld.hasSetup);
    }

    @Test
    public void provisioningCancelledRepeatedly() throws Exception {
        mWorld.addApp("a.app", 0, false);
        prepare();
        confirm();
        mEngine.reconcile();
        for (int i = 0; i < 3; i++) {
            mEngine.beginProvisioning();
            mEngine.onProvisioningResult(false);
            assertEquals(RebuildState.AWAITING_PROVISIONING, state());
            assertEquals(RebuildError.PROVISIONING_CANCELLED, mEngine.getOperation().error);
            restartProcess();
        }
        assertTrue(hasStagedFiles());
        provision();
        mEngine.restore(mWorld.work);
        assertEquals(RebuildState.COMPLETED, state());
    }

    @Test
    public void provisioningNotAllowed() throws Exception {
        prepare();
        confirm();
        mEngine.reconcile();
        mWorld.provisioningAllowed = false;
        assertFalse(mEngine.canProvision());
        assertError(RebuildError.PROVISIONING_NOT_ALLOWED, () -> mEngine.beginProvisioning());
        assertEquals(RebuildState.AWAITING_PROVISIONING, state());
    }

    @Test
    public void provisioningReportsSuccessWithoutProfile() throws Exception {
        prepare();
        confirm();
        mEngine.reconcile();
        mEngine.beginProvisioning();
        mEngine.onProvisioningResult(true);
        mEngine.reconcile();
        assertEquals(RebuildState.AWAITING_PROVISIONING, state());
    }

    @Test
    public void newProfileMustBeReady() throws Exception {
        prepare();
        confirm();
        provision();
        mWorld.work.unlocked = false;
        assertError(RebuildError.PROFILE_NOT_READY, () -> mEngine.restore(mWorld.work));
        mWorld.work.unlocked = true;
        mWorld.work.instanceId = mEngine.getOperation().oldInstanceId;
        assertError(RebuildError.PROFILE_NOT_READY, () -> mEngine.restore(mWorld.work));
        assertEquals(RebuildState.WAITING_FOR_PROFILE_READY, state());
    }

    @Test
    public void connectionLostDuringRestoration() throws Exception {
        for (int i = 0; i < 4; i++) mWorld.addApp("a.app" + i, 1, false);
        prepare();
        confirm();
        provision();
        mWorld.work.dieAfterInstalls = 2;
        try {
            mEngine.restore(mWorld.work);
            fail();
        } catch (IOException e) {
            // expected
        }
        assertEquals(RebuildState.RESTORING_APPLICATIONS, state());
        // Same as a reboot
        restartProcess();
        mWorld.work.alive = true;
        mEngine.reconcile();
        mEngine.restore(mWorld.work);
        assertEquals(RebuildState.COMPLETED, state());
        // Nothing was installed twice, even though we missed the result of the second one
        assertEquals(4, mWorld.work.installed.size());
        assertEquals(4, mEngine.getOperation().countStatus(AppEntry.Status.RESTORED));
    }

    @Test
    public void failedAppsCanBeRetried() throws Exception {
        mWorld.addApp("a.good", 0, false);
        mWorld.addApp("a.bad", 0, false);
        prepare();
        confirm();
        provision();
        mWorld.work.declined.add("a.bad");
        mEngine.restore(mWorld.work);
        assertEquals(RebuildState.PARTIALLY_COMPLETED, state());
        assertEquals("declined", mEngine.getOperation().findApp("a.bad").statusDetail);
        // Its files are still needed
        assertTrue(hasStagedFiles());
        restartProcess();
        assertTrue(hasStagedFiles());
        mWorld.work.declined.clear();
        mEngine.restore(mWorld.work);
        assertEquals(RebuildState.COMPLETED, state());
        assertEquals(2, mWorld.work.installed.size());
        assertFalse(hasStagedFiles());
        assertEquals(1, mStore.loadHistory().length());
    }

    @Test
    public void newProfileRemovedDuringRestoration() throws Exception {
        mWorld.addApp("a.one", 0, false);
        mWorld.addApp("a.two", 0, false);
        mWorld.addPersonal("a.one");
        mWorld.addPersonal("a.two");
        prepare();
        confirm();
        provision();
        mWorld.work.dieAfterInstalls = 1;
        try {
            mEngine.restore(mWorld.work);
            fail();
        } catch (IOException e) {
            // expected
        }
        mWorld.work = null;
        provision();
        mEngine.restore(mWorld.work);
        assertEquals(RebuildState.COMPLETED, state());
        assertEquals(2, mWorld.work.apps.size());
        assertEquals(1, mWorld.wipes.size());
    }

    @Test
    public void profileRemovedByUserBeforeConfirmation() throws Exception {
        mWorld.addApp("a.app", 0, false);
        prepare();
        mWorld.work = null;
        provision();
        mEngine.restore(mWorld.work);
        assertEquals(RebuildState.COMPLETED, state());
        assertTrue(mWorld.wipes.isEmpty());
    }

    @Test
    public void discardAlwaysWorks() throws Exception {
        mWorld.addApp("a.app", 0, false);
        prepare();
        confirm();
        mEngine.reconcile();
        mEngine.discard();
        assertEquals(RebuildState.CANCELLED, state());
        assertFalse(hasStagedFiles());
        mEngine.clear();
        restartProcess();
        assertNull(mEngine.getOperation());
    }

    @Test
    public void discardWithNewProfileDoesNotLeadToSetupWizard() throws Exception {
        prepare();
        confirm();
        provision();
        mWorld.hasSetup = false;
        mEngine.discard();
        assertTrue(mWorld.hasSetup);
    }

    @Test
    public void noAppIsSilentlyOmitted() throws Exception {
        mWorld.addApp("a.cloned", 0, false);
        mWorld.addPersonal("a.cloned");
        mWorld.addApp("a.staged", 1, false);
        mWorld.addApp("a.manual", 0, false).entry.signers = Collections.emptyList();
        mWorld.addApp("a.excluded", 0, false);
        mWorld.addApp("sys.gone", 0, true);
        mWorld.excluded.add("a.excluded");
        prepare();
        confirm();
        provision();
        mWorld.work.availableSystemApps.clear();
        mEngine.restore(mWorld.work);
        List<AppEntry> apps = mEngine.getOperation().apps;
        assertEquals(5, apps.size());
        for (AppEntry app : apps) assertNotEquals(AppEntry.Status.PENDING, app.status);
        assertEquals(AppEntry.Status.FAILED, status("sys.gone"));
        assertEquals(AppEntry.Status.NEEDS_MANUAL_INSTALL, status("a.manual"));
    }

    private static class DelegatingWorkProfile implements WorkProfile {
        private final WorkProfile mInner;

        DelegatingWorkProfile(WorkProfile inner) {
            mInner = inner;
        }

        @Override public Identity identify() throws IOException { return mInner.identify(); }
        @Override public Scan scan() throws IOException { return mInner.scan(); }
        @Override public java.io.InputStream openApk(String p, int i) throws IOException { return mInner.openApk(p, i); }
        @Override public RebuildError removeProfile(String o, String i, WipeGuard.Authorizer a) throws IOException { return mInner.removeProfile(o, i, a); }
        @Override public InstalledApp query(String p) throws IOException { return mInner.query(p); }
        @Override public InstallResult install(String p, List<File> a) throws IOException { return mInner.install(p, a); }
        @Override public boolean installExisting(String p) throws IOException { return mInner.installExisting(p); }
        @Override public boolean enableSystemApp(String p) throws IOException { return mInner.enableSystemApp(p); }
        @Override public boolean setFrozen(String p, boolean f) throws IOException { return mInner.setFrozen(p, f); }
        @Override public void applySettings(org.json.JSONObject s) throws IOException { mInner.applySettings(s); }
    }
}
