package net.typeblog.shelter.rebuild;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

// Drives a rebuild from one persisted state to the next. Knows nothing about Android.
// All methods block, and must be called from one single thread, unless noted otherwise.
public class RebuildEngine {
    public static class RebuildException extends Exception {
        public final RebuildError error;

        public RebuildException(RebuildError error) {
            super(error.name());
            this.error = error;
        }
    }

    public interface Listener {
        // Something about the operation has changed. Called from arbitrary threads.
        void onUpdate();
    }

    private static class Cancelled extends IOException {}

    // How long it may take until the old profile disappears before we ask the user for help
    public static final long REMOVAL_TIMEOUT = 2 * 60 * 1000;
    private static final int STAGING_THREADS = 2;

    private final RebuildPlatform mPlatform;
    private final RebuildStateStore mStore;
    private final ApkStagingManager mStaging;
    private final RestorePlanner mPlanner;
    private final Listener mListener;

    private volatile RebuildOperation mOp = null;
    private volatile boolean mCancelled = false;
    private volatile String mCurrentApp = null;
    private final AtomicLong mBytesDone = new AtomicLong();
    private volatile long mBytesTotal = 0;
    // "<operation>/<instance>" that may be wiped right now. Only ever set during confirm(), never
    // persisted, and consumed by the first question.
    private final AtomicReference<String> mPendingAuthorization = new AtomicReference<>();
    private long mPhaseStart = 0;
    // Not persisted on purpose: if our process dies in between we don't know what we have been
    // waiting for, and would rather have no number than a wrong one.
    private long mRemovalStart = -1;
    private long mProvisioningStart = -1;

    public RebuildEngine(RebuildPlatform platform, RebuildStateStore store, ApkStagingManager staging,
                         RestorePlanner planner, Listener listener) {
        mPlatform = platform;
        mStore = store;
        mStaging = staging;
        mPlanner = planner;
        mListener = listener;
    }

    // === Accessors, callable from any thread ===
    public RebuildOperation getOperation() {
        return mOp;
    }

    public String getCurrentApp() {
        return mCurrentApp;
    }

    public long getBytesDone() {
        return mBytesDone.get();
    }

    public long getBytesTotal() {
        return mBytesTotal;
    }

    public boolean hasActiveOperation() {
        RebuildOperation op = mOp;
        return op != null && !op.state.isFinished();
    }

    // === State handling ===
    private void transition(RebuildState next, RebuildError error) throws RebuildException {
        RebuildState old = mOp.state;
        if (!old.canTransitionTo(next)) {
            throw new IllegalStateException(old + " -> " + next);
        }
        RebuildError oldError = mOp.error;
        long oldSince = mOp.stateSince;
        mOp.state = next;
        mOp.error = error;
        if (old != next) mOp.stateSince = mPlatform.wallClock();
        try {
            mStore.save(mOp);
        } catch (IOException e) {
            // Never act upon a state that we would not remember
            mOp.state = old;
            mOp.error = oldError;
            mOp.stateSince = oldSince;
            throw new RebuildException(RebuildError.STATE_NOT_SAVED);
        }
        mListener.onUpdate();
    }

    private void save() throws RebuildException {
        transition(mOp.state, mOp.error);
    }

    private void startPhase() {
        mPhaseStart = mPlatform.elapsed();
    }

    private void endPhase(String name) {
        mOp.addTiming(name, mPlatform.elapsed() - mPhaseStart);
        mPhaseStart = mPlatform.elapsed();
    }

    // Load what was left by a previous process. Returns false if there is a file that is damaged
    // beyond repair, in which case there is nothing we could continue from.
    public boolean load() {
        try {
            mOp = mStore.load();
        } catch (IOException e) {
            mOp = null;
            return false;
        }
        mStaging.deleteAllExcept(hasActiveOperation() ? mOp.id : null);
        return true;
    }

    // Compare what we remember with what is really there. Never does anything destructive and
    // never starts anything by itself. Safe to be called at any time between other operations.
    public void reconcile() throws RebuildException {
        if (!hasActiveOperation()) return;
        boolean oldPresent = mOp.oldProfileSerial < 0 || mPlatform.isProfilePresent(mOp.oldProfileSerial);

        if (mOp.state.isBeforeRemoval()) {
            if (oldPresent) return; // prepare() or cancel() will deal with it
            if (!mOp.snapshotVerified) {
                // Removed by someone else before we were ready. The staged APKs are incomplete.
                finish(RebuildState.FAILED, RebuildError.WORK_PROFILE_UNAVAILABLE);
                return;
            }
            onRemoved();
        } else if (mOp.state.isRemovalPending() || mOp.state == RebuildState.RECOVERY_REQUIRED) {
            if (!oldPresent) {
                onRemoved();
            } else if (mOp.state.isRemovalPending()
                    && Math.abs(mPlatform.wallClock() - mOp.stateSince) > REMOVAL_TIMEOUT) {
                // It did not work, or we never got to ask for it. We can't tell, so don't repeat it
                if (mOp.state == RebuildState.REMOVAL_REQUESTED) {
                    transition(RebuildState.WAITING_FOR_REMOVAL, mOp.error);
                }
                transition(RebuildState.RECOVERY_REQUIRED, RebuildError.REMOVAL_NOT_OBSERVED);
            }
        } else if (mOp.state.isAfterRemoval() || mOp.state == RebuildState.PARTIALLY_COMPLETED) {
            boolean available = mPlatform.isShelterProfileAvailable();
            if (available && (mOp.state == RebuildState.PROFILE_REMOVED
                    || mOp.state == RebuildState.AWAITING_PROVISIONING
                    || mOp.state == RebuildState.PROVISIONING)) {
                if (mOp.state == RebuildState.PROFILE_REMOVED) {
                    transition(RebuildState.AWAITING_PROVISIONING, RebuildError.NONE);
                }
                transition(RebuildState.WAITING_FOR_PROFILE_READY, RebuildError.NONE);
                mPlatform.onProfileAvailable();
            } else if (!available && mOp.newProfileSerial >= 0
                    && !mPlatform.isProfilePresent(mOp.newProfileSerial)) {
                // The new one is gone, too
                mOp.newProfileSerial = -1;
                mOp.newInstanceId = null;
                mPlatform.onProfileRemoved();
                transition(RebuildState.AWAITING_PROVISIONING, RebuildError.NONE);
            } else if (!available && mOp.state == RebuildState.WAITING_FOR_PROFILE_READY
                    && mOp.newProfileSerial < 0 && mPlatform.isProvisioningAllowed()) {
                // Android would not allow another profile if there really was a new one
                transition(RebuildState.AWAITING_PROVISIONING, RebuildError.PROVISIONING_CANCELLED);
            } else if (mOp.state == RebuildState.PROFILE_REMOVED) {
                // We might have crashed before cleaning up
                mPlatform.onProfileRemoved();
                transition(RebuildState.AWAITING_PROVISIONING, RebuildError.NONE);
            }
        }
    }

    private void onRemoved() throws RebuildException {
        if (mOp.state.isRemovalPending() && mRemovalStart >= 0) {
            mOp.addTiming(RebuildOperation.TIME_REMOVAL, mPlatform.elapsed() - mRemovalStart);
        }
        mRemovalStart = -1;
        transition(RebuildState.PROFILE_REMOVED, RebuildError.NONE);
        mPlatform.onProfileRemoved();
        transition(RebuildState.AWAITING_PROVISIONING, RebuildError.NONE);
    }

    // === Preparation ===
    private WorkProfile.Identity identify(WorkProfile work) throws RebuildException {
        try {
            WorkProfile.Identity ret = work.identify();
            if (!ret.profileOwner || !ret.managedProfile || ret.serial < 0 || ret.instanceId == null
                    || !mPlatform.isProfilePresent(ret.serial)) {
                throw new RebuildException(RebuildError.NOT_A_SHELTER_PROFILE);
            }
            return ret;
        } catch (IOException e) {
            throw new RebuildException(RebuildError.WORK_PROFILE_UNAVAILABLE);
        }
    }

    private WorkProfile.Scan scan(WorkProfile work) throws RebuildException {
        try {
            return work.scan();
        } catch (IOException e) {
            throw new RebuildException(RebuildError.WORK_PROFILE_UNAVAILABLE);
        }
    }

    // Scan and plan without creating an operation, for display
    public List<AppEntry> preview(WorkProfile work) throws RebuildException {
        identify(work);
        List<AppEntry> apps = scan(work).apps;
        planAll(apps);
        return apps;
    }

    private void planAll(List<AppEntry> apps) {
        for (AppEntry app : apps) {
            mPlanner.plan(app, app.system ? null : mPlatform.getPersonalApp(app.packageName));
            app.selected = !mPlatform.isExcluded(app.packageName);
        }
    }

    // Get everything ready for AWAITING_CONFIRMATION. Also used to start over after an
    // interrupted preparation, in which case copies that are still good will be reused.
    public void prepare(WorkProfile work, RebuildOptions options) throws RebuildException {
        RebuildOperation previous = null;
        if (hasActiveOperation()) {
            if (!mOp.state.isBeforeRemoval()) throw new RebuildException(RebuildError.ALREADY_RUNNING);
            previous = mOp;
        }
        WorkProfile.Identity identity = identify(work);
        if (previous != null && (previous.oldProfileSerial != identity.serial
                || !identity.instanceId.equals(previous.oldInstanceId))) {
            throw new RebuildException(RebuildError.WRONG_PROFILE);
        }

        mCancelled = false;
        RebuildOperation op = new RebuildOperation();
        op.id = previous != null ? previous.id : UUID.randomUUID().toString();
        op.createdAt = mPlatform.wallClock();
        op.stateSince = op.createdAt;
        op.oldProfileSerial = identity.serial;
        op.oldInstanceId = identity.instanceId;
        op.options = options;
        mOp = op;
        mStaging.deleteAllExcept(op.id);

        try {
            transition(RebuildState.SCANNING, RebuildError.NONE);
            startPhase();
            WorkProfile.Scan scan = scan(work);
            endPhase(RebuildOperation.TIME_SCAN);

            transition(RebuildState.PREPARING_SNAPSHOT, RebuildError.NONE);
            planAll(scan.apps);
            for (AppEntry app : scan.apps) {
                if (!options.restoreApps) app.selected = false;
                if (!app.selected) app.status = AppEntry.Status.SKIPPED;
            }
            op.apps.addAll(scan.apps);
            op.settings = scan.settings;
            try {
                mPlatform.captureSettings(op.settings);
            } catch (JSONException e) {
                throw new RebuildException(RebuildError.STATE_NOT_SAVED);
            }
            endPhase(RebuildOperation.TIME_SNAPSHOT);

            transition(RebuildState.STAGING_APPLICATIONS, RebuildError.NONE);
            stageAll(work, previous);
            endPhase(RebuildOperation.TIME_STAGING);

            transition(RebuildState.VERIFYING_SNAPSHOT, RebuildError.NONE);
            if (!verifySnapshot()) throw new RebuildException(RebuildError.SNAPSHOT_DAMAGED);
            // Read it back from disk as well
            try {
                RebuildOperation stored = mStore.load();
                if (stored == null || !stored.id.equals(op.id) || stored.apps.size() != op.apps.size()) {
                    throw new RebuildException(RebuildError.STATE_NOT_SAVED);
                }
            } catch (IOException e) {
                throw new RebuildException(RebuildError.STATE_NOT_SAVED);
            }
            endPhase(RebuildOperation.TIME_VERIFY);
            if (mCancelled) throw new Cancelled();
            op.snapshotVerified = true;
            transition(RebuildState.AWAITING_CONFIRMATION, RebuildError.NONE);
        } catch (Cancelled e) {
            finish(RebuildState.CANCELLED, RebuildError.NONE);
        } catch (RebuildException e) {
            finish(mCancelled ? RebuildState.CANCELLED : RebuildState.FAILED, e.error);
            throw e;
        } finally {
            mCurrentApp = null;
        }
    }

    private void stageAll(WorkProfile work, RebuildOperation previous) throws RebuildException, Cancelled {
        mBytesDone.set(0);
        mBytesTotal = RestorePlanner.stagingSize(mOp.apps);

        List<AppEntry> todo = new ArrayList<>();
        long reusable = 0;
        for (AppEntry app : mOp.apps) {
            if (!app.selected || app.strategy != AppEntry.Strategy.STAGED_APK) continue;
            AppEntry old = previous == null ? null : previous.findApp(app.packageName);
            if (old != null && old.versionCode == app.versionCode && old.apkSizes.equals(app.apkSizes)
                    && old.hasSameSigners(app.signers) && mStaging.verify(mOp.id, old)) {
                app.staged = old.staged;
                reusable += app.totalApkSize();
                mBytesDone.addAndGet(app.totalApkSize());
            } else {
                todo.add(app);
            }
        }
        if (mStaging.getFreeSpace() < RestorePlanner.requiredSpace(mOp.apps) - reusable) {
            throw new RebuildException(RebuildError.INSUFFICIENT_STORAGE);
        }

        ExecutorService executor = Executors.newFixedThreadPool(STAGING_THREADS);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (AppEntry app : todo) {
                futures.add(executor.submit(() -> {
                    if (mCancelled) throw new Cancelled();
                    mCurrentApp = app.label;
                    mListener.onUpdate();
                    mStaging.stage(mOp.id, app, (index) -> work.openApk(app.packageName, index), (delta) -> {
                        if (mCancelled) throw new Cancelled();
                        mBytesDone.addAndGet(delta);
                        mListener.onUpdate();
                    });
                    return null;
                }));
            }
            boolean failed = false;
            for (Future<?> future : futures) {
                try {
                    future.get();
                } catch (ExecutionException e) {
                    failed = true;
                    // No point in going on with the remaining ones
                    executor.shutdownNow();
                    break;
                }
            }
            if (mCancelled) throw new Cancelled();
            if (failed) throw new RebuildException(RebuildError.STAGING_FAILED);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RebuildException(RebuildError.STAGING_FAILED);
        } finally {
            executor.shutdownNow();
            try {
                // Nobody may write to the directory after we are done with it
                executor.awaitTermination(1, java.util.concurrent.TimeUnit.MINUTES);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // Whether everything that we promised to restore is still restorable without the old profile
    private boolean verifySnapshot() {
        for (AppEntry app : mOp.apps) {
            if (!app.selected) continue;
            if (app.strategy == AppEntry.Strategy.STAGED_APK) {
                if (!mStaging.verify(mOp.id, app)
                        || !mPlatform.matchesArchive(mStaging.getFiles(mOp.id, app).get(0), app)) {
                    return false;
                }
            } else if (app.strategy == AppEntry.Strategy.CLONE_PERSONAL) {
                RestorePlanner.PersonalApp personal = mPlatform.getPersonalApp(app.packageName);
                if (personal == null || !app.hasSameSigners(personal.signers)) return false;
            }
        }
        return true;
    }

    // Callable from any thread. Stops a running preparation as soon as possible.
    public void requestCancel() {
        mCancelled = true;
    }

    // === The point of no return ===
    public List<AppEntry> getUnrestorableApps() {
        List<AppEntry> ret = new ArrayList<>();
        for (AppEntry app : mOp.apps) {
            if (app.selected && app.strategy == AppEntry.Strategy.MANUAL) ret.add(app);
        }
        return ret;
    }

    // To be called ONLY as a direct result of the user pressing the button in the final dialog.
    public void confirmRemoval(WorkProfile work, String operationId, boolean acceptPartial) throws RebuildException {
        if (mOp == null || !mOp.id.equals(operationId) || mOp.state != RebuildState.AWAITING_CONFIRMATION
                || !mOp.snapshotVerified) {
            throw new RebuildException(RebuildError.NOT_CONFIRMABLE);
        }
        if (mOp.options.dryRun) throw new RebuildException(RebuildError.DRY_RUN);
        if (!acceptPartial && !getUnrestorableApps().isEmpty()) {
            throw new RebuildException(RebuildError.PARTIAL_RESTORE_NOT_ACCEPTED);
        }

        // The user might have taken their time. Check everything again.
        WorkProfile.Identity identity = identify(work);
        if (identity.serial != mOp.oldProfileSerial || !identity.instanceId.equals(mOp.oldInstanceId)) {
            throw new RebuildException(RebuildError.WRONG_PROFILE);
        }
        // Nothing has been requested yet, so this can be tried again after a reboot
        if (!identity.removable) throw new RebuildException(RebuildError.WIPE_POLICY_NOT_GRANTED);
        if (!isSnapshotCurrent(scan(work).apps)) throw new RebuildException(RebuildError.SNAPSHOT_OUTDATED);
        if (!verifySnapshot()) throw new RebuildException(RebuildError.SNAPSHOT_DAMAGED);

        mOp.consentAt = mPlatform.wallClock();
        mRemovalStart = mPlatform.elapsed();
        transition(RebuildState.REMOVAL_REQUESTED, RebuildError.NONE);

        mPendingAuthorization.set(operationId + "/" + identity.instanceId);
        RebuildError result = null;
        try {
            result = work.removeProfile(operationId, identity.instanceId, this::authorizeRemoval);
        } catch (IOException e) {
            // Quite likely: the process we are talking to gets killed by what we ask it to do
        } finally {
            mPendingAuthorization.set(null);
        }

        transition(RebuildState.WAITING_FOR_REMOVAL, RebuildError.NONE);
        if (result != null && result != RebuildError.NONE) {
            transition(RebuildState.RECOVERY_REQUIRED, result);
        }
    }

    // Called on a Binder thread while confirmRemoval() is blocking
    private boolean authorizeRemoval(String operationId, String instanceId) {
        RebuildOperation op = mOp;
        String pending = mPendingAuthorization.getAndSet(null);
        return pending != null && pending.equals(operationId + "/" + instanceId)
                && op != null && op.state == RebuildState.REMOVAL_REQUESTED && op.snapshotVerified;
    }

    private boolean isSnapshotCurrent(List<AppEntry> now) {
        if (now.size() != mOp.apps.size()) return false;
        Map<String, AppEntry> map = new HashMap<>();
        for (AppEntry app : now) map.put(app.packageName, app);
        for (AppEntry app : mOp.apps) {
            AppEntry current = map.get(app.packageName);
            if (current == null || current.versionCode != app.versionCode
                    || !current.apkSizes.equals(app.apkSizes) || current.hidden != app.hidden) {
                return false;
            }
        }
        return true;
    }

    // === Provisioning ===
    public boolean canProvision() {
        return mOp != null && mOp.state == RebuildState.AWAITING_PROVISIONING
                && mPlatform.isProvisioningAllowed();
    }

    // To be called right before launching the system's provisioning UI
    public void beginProvisioning() throws RebuildException {
        reconcile();
        if (mOp == null || mOp.state != RebuildState.AWAITING_PROVISIONING) {
            throw new RebuildException(RebuildError.NOT_CONFIRMABLE);
        }
        if (!mPlatform.isProvisioningAllowed()) {
            transition(RebuildState.AWAITING_PROVISIONING, RebuildError.PROVISIONING_NOT_ALLOWED);
            throw new RebuildException(RebuildError.PROVISIONING_NOT_ALLOWED);
        }
        mPlatform.resetAuthentication();
        mProvisioningStart = mPlatform.elapsed();
        transition(RebuildState.PROVISIONING, RebuildError.NONE);
    }

    // The result alone proves nothing. It is just a hint about when to look.
    public void onProvisioningResult(boolean accepted) throws RebuildException {
        if (mOp == null || mOp.state != RebuildState.PROVISIONING) return;
        if (accepted || mPlatform.isShelterProfileAvailable()) {
            transition(RebuildState.WAITING_FOR_PROFILE_READY, RebuildError.NONE);
        } else {
            mProvisioningStart = -1;
            transition(RebuildState.AWAITING_PROVISIONING, RebuildError.PROVISIONING_CANCELLED);
        }
    }

    // === Restoration ===
    // Verify the new profile and restore everything that has not been restored yet.
    // An IOException means that the connection was lost; call it again with a new one.
    public void restore(WorkProfile work) throws RebuildException, IOException {
        if (mOp == null || !(mOp.state == RebuildState.WAITING_FOR_PROFILE_READY || mOp.state.isRestoring()
                || mOp.state == RebuildState.PARTIALLY_COMPLETED)) {
            throw new RebuildException(RebuildError.NOT_CONFIRMABLE);
        }
        boolean retry = mOp.state == RebuildState.PARTIALLY_COMPLETED;
        WorkProfile.Identity identity = work.identify();
        if (!identity.profileOwner || !identity.managedProfile || !identity.unlocked
                || identity.serial < 0 || identity.instanceId == null
                || identity.serial == mOp.oldProfileSerial || identity.instanceId.equals(mOp.oldInstanceId)) {
            throw new RebuildException(RebuildError.PROFILE_NOT_READY);
        }

        transition(RebuildState.WAITING_FOR_PROFILE_READY, RebuildError.NONE);
        if (!identity.instanceId.equals(mOp.newInstanceId)) {
            // Nothing we did in any earlier profile counts
            for (AppEntry app : mOp.apps) {
                if (app.selected) app.status = AppEntry.Status.PENDING;
            }
            mOp.settingsRestored = false;
        } else if (retry) {
            for (AppEntry app : mOp.apps) {
                if (app.status == AppEntry.Status.FAILED || app.status == AppEntry.Status.NEEDS_MANUAL_INSTALL) {
                    app.status = AppEntry.Status.PENDING;
                }
            }
        }
        mPlatform.onProfileAvailable();
        if (mProvisioningStart >= 0) {
            mOp.addTiming(RebuildOperation.TIME_PROVISIONING, mPlatform.elapsed() - mProvisioningStart);
            mProvisioningStart = -1;
        }
        mOp.newProfileSerial = identity.serial;
        mOp.newInstanceId = identity.instanceId;
        transition(RebuildState.RESTORING_APPLICATIONS, RebuildError.NONE);

        try {
            // System applications first, as they never need any interaction
            for (AppEntry app : mOp.apps) if (app.system) restoreApp(work, app);
            for (AppEntry app : mOp.apps) if (!app.system) restoreApp(work, app);
        } finally {
            mCurrentApp = null;
        }

        transition(RebuildState.RESTORING_SETTINGS, RebuildError.NONE);
        startPhase();
        if (mOp.options.restoreFrozen) {
            for (AppEntry app : mOp.apps) {
                if (app.hidden && app.status.isPresent() && !work.setFrozen(app.packageName, true)) {
                    app.statusDetail = "FREEZE_FAILED";
                }
            }
        }
        if (mOp.options.restoreSettings) {
            try {
                List<String> present = new ArrayList<>();
                for (AppEntry app : mOp.apps) if (app.status.isPresent()) present.add(app.packageName);
                mPlatform.restoreSettings(mOp.settings, present);
                work.applySettings(mOp.settings);
                mOp.settingsRestored = true;
            } catch (JSONException e) {
                mOp.settingsRestored = false;
            }
        }
        endPhase(RebuildOperation.TIME_SETTINGS);

        transition(RebuildState.VERIFYING_RESTORE, RebuildError.NONE);
        for (AppEntry app : mOp.apps) {
            if (app.status.isPresent() && !isInstalled(work, app)) app.status = AppEntry.Status.FAILED;
        }
        boolean complete = mOp.countStatus(AppEntry.Status.FAILED, AppEntry.Status.NEEDS_MANUAL_INSTALL) == 0;
        finish(complete ? RebuildState.COMPLETED : RebuildState.PARTIALLY_COMPLETED, RebuildError.NONE);
    }

    private static boolean isInstalled(WorkProfile work, AppEntry app) throws IOException {
        WorkProfile.InstalledApp installed = work.query(app.packageName);
        return installed != null && (app.system || app.hasSameSigners(installed.signers));
    }

    private void restoreApp(WorkProfile work, AppEntry app) throws RebuildException, IOException {
        if (!app.selected) return;
        if (app.status != AppEntry.Status.PENDING && app.status != AppEntry.Status.INSTALLING) return;
        mCurrentApp = app.label;

        if (isInstalled(work, app)) {
            // Includes the case that we were interrupted right after a successful installation
            app.status = app.status == AppEntry.Status.INSTALLING
                    ? AppEntry.Status.RESTORED : AppEntry.Status.ALREADY_PRESENT;
            mStaging.deleteApp(mOp.id, app);
            save();
            return;
        }

        app.statusDetail = "";
        boolean success = false;
        if (app.strategy == AppEntry.Strategy.MANUAL) {
            app.status = AppEntry.Status.NEEDS_MANUAL_INSTALL;
            save();
            return;
        }
        app.status = AppEntry.Status.INSTALLING;
        save();
        if (app.strategy == AppEntry.Strategy.SYSTEM_APP) {
            success = work.enableSystemApp(app.packageName);
        } else {
            List<File> apks;
            if (app.strategy == AppEntry.Strategy.STAGED_APK) {
                apks = mStaging.verify(mOp.id, app) ? mStaging.getFiles(mOp.id, app) : new ArrayList<>();
                // The user may have installed it in the personal profile in the meantime
                if (apks.isEmpty()) apks = getMatchingPersonalApks(app);
            } else {
                apks = getMatchingPersonalApks(app);
                if (!apks.isEmpty()) success = work.installExisting(app.packageName);
            }
            if (!success && apks.isEmpty()) {
                app.statusDetail = "APK_MISSING";
            } else if (!success) {
                WorkProfile.InstallResult result = work.install(app.packageName, apks);
                mOp.addTiming(RebuildOperation.TIME_INSTALL_COPY, result.copyMillis);
                mOp.addTiming(RebuildOperation.TIME_INSTALL_SYSTEM, result.systemMillis);
                success = result.success;
                if (result.message != null) app.statusDetail = result.message;
            }
        }
        app.status = success && isInstalled(work, app) ? AppEntry.Status.RESTORED : AppEntry.Status.FAILED;
        if (app.status == AppEntry.Status.RESTORED) {
            app.statusDetail = "";
            save();
            mStaging.deleteApp(mOp.id, app);
        }
        save();
    }

    private List<File> getMatchingPersonalApks(AppEntry app) {
        RestorePlanner.PersonalApp personal = mPlatform.getPersonalApp(app.packageName);
        if (personal == null || !app.hasSameSigners(personal.signers)) return new ArrayList<>();
        return mPlatform.getPersonalApks(app.packageName);
    }

    // === Ending an operation ===
    private void finish(RebuildState state, RebuildError error) throws RebuildException {
        mOp.finishedAt = mPlatform.wallClock();
        transition(state, error);
        try {
            mStore.addHistory(mOp);
        } catch (IOException e) {
            // Not important
        }
        if (state.isFinished()) mStaging.deleteAllExcept(null);
    }

    // Give up, and delete everything that we kept for recovery. Never touches any profile.
    public void discard() throws RebuildException {
        if (!hasActiveOperation()) {
            clear();
            return;
        }
        if (mOp.state == RebuildState.PARTIALLY_COMPLETED) {
            // The result stays what it was, it's just that nobody is going to retry it
            mOp = null;
            mStore.clear();
            mStaging.deleteAllExcept(null);
            mListener.onUpdate();
            return;
        }
        if (mOp.state.isAfterRemoval() && mPlatform.isShelterProfileAvailable()) mPlatform.onProfileAvailable();
        finish(RebuildState.CANCELLED, RebuildError.NONE);
    }

    // Forget about a finished operation once the user has seen its result
    public void clear() {
        if (hasActiveOperation()) return;
        mOp = null;
        mStore.clear();
        mStaging.deleteAllExcept(null);
    }
}
