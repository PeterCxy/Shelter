package net.typeblog.shelter.rebuild;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.core.content.ContextCompat;

import net.typeblog.shelter.util.AuthenticationUtility;
import net.typeblog.shelter.util.LocalStorageManager;

import org.json.JSONArray;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

// Connects RebuildEngine with Android. There is one per process, and only in the personal
// profile. It outlives activities, but everything that needs one (starting the provisioning,
// connecting to the work profile, confirming installations) is done by whichever Host is
// currently in the foreground. All public methods are to be called on the main thread.
public class RebuildCoordinator {
    public interface Host {
        // To be answered with onWorkProfileConnected()
        void connectWorkProfile();
        // To be answered with onProvisioningResult(). False if it cannot be launched at all.
        boolean startProvisioning();
        boolean confirmInstallation(PendingIntent confirmation);
        void onRebuildUpdated();
    }

    private static final long POLL_INTERVAL = 1000;
    private static final int MAX_CONNECTION_ATTEMPTS = 3;

    private static RebuildCoordinator sInstance = null;

    public static synchronized RebuildCoordinator getInstance(Context context) {
        if (sInstance == null) sInstance = new RebuildCoordinator(context.getApplicationContext());
        return sInstance;
    }

    private final Context mContext;
    private final AndroidRebuildPlatform mPlatform;
    private final RebuildStateStore mStore;
    private final ApkStagingManager mStaging;
    private final RebuildEngine mEngine;
    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor();
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    // === Main thread only ===
    private Host mHost = null;
    private RemoteWorkProfile mWork = null;
    private PendingIntent mPendingConfirmation = null;
    private boolean mConfirmationShown = false;
    private boolean mConnecting = false;
    private int mConnectionAttempts = 0;
    private boolean mBusy = false;
    private boolean mUpdateQueued = false;
    private boolean mDamaged = false;
    private boolean mPostponed = false;
    private List<AppEntry> mPreview = null;
    // Something went wrong that does not change the state of the operation
    private RebuildError mError = RebuildError.NONE;
    // The user is following along, so go on with the next step without asking
    private boolean mContinue = false;

    private final Runnable mPoll = this::advance;

    private RebuildCoordinator(Context context) {
        mContext = context;
        mPlatform = new AndroidRebuildPlatform(context);
        // Never part of any backup, and never accessible from the work profile
        File dir = new File(context.getNoBackupFilesDir(), "rebuild");
        mStore = new RebuildStateStore(dir);
        mStaging = new ApkStagingManager(new File(dir, "staging"));
        mEngine = new RebuildEngine(mPlatform, mStore, mStaging,
                new RestorePlanner(Build.VERSION.SDK_INT), () -> onEngineUpdate());
        // Small, and everything else depends on it
        mDamaged = !mEngine.load();

        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_MANAGED_PROFILE_ADDED);
        filter.addAction(Intent.ACTION_MANAGED_PROFILE_REMOVED);
        filter.addAction(Intent.ACTION_MANAGED_PROFILE_AVAILABLE);
        filter.addAction(Intent.ACTION_MANAGED_PROFILE_UNLOCKED);
        ContextCompat.registerReceiver(context, new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                // Just a hint. What counts is what we see when we look.
                if (mEngine.hasActiveOperation()) advance();
            }
        }, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    // === For the UI ===
    public RebuildOperation getOperation() {
        return mEngine.getOperation();
    }

    public boolean hasActiveOperation() {
        return mEngine.hasActiveOperation();
    }

    // The old profile might be gone and the new one is not completely ready yet
    public boolean isRecoveryPending() {
        RebuildOperation op = mEngine.getOperation();
        return op != null && (op.state.isRemovalPending() || op.state.isAfterRemoval()
                || op.state == RebuildState.RECOVERY_REQUIRED || op.state == RebuildState.PARTIALLY_COMPLETED);
    }

    // Whether the rebuild should be shown instead of the normal UI
    public boolean shouldTakeOver() {
        RebuildOperation op = mEngine.getOperation();
        if (!isRecoveryPending()) return false;
        if (!mPlatform.isShelterProfileAvailable()) return true;
        return !mPostponed && op.state != RebuildState.PARTIALLY_COMPLETED
                && op.state != RebuildState.RECOVERY_REQUIRED;
    }

    // The user wants to use Shelter and come back to this later
    public void postpone() {
        mPostponed = true;
        mContinue = false;
    }

    public boolean isBusy() {
        return mBusy;
    }

    public boolean isDamaged() {
        return mDamaged;
    }

    public RebuildError getError() {
        RebuildOperation op = mEngine.getOperation();
        return mError != RebuildError.NONE || op == null ? mError : op.error;
    }

    public boolean isWorkProfilePaused() {
        return mPlatform.isAnyProfilePaused();
    }

    public List<AppEntry> getPreview() {
        return mPreview;
    }

    public String getCurrentApp() {
        return mEngine.getCurrentApp();
    }

    public long getBytesDone() {
        return mEngine.getBytesDone();
    }

    public long getBytesTotal() {
        return mEngine.getBytesTotal();
    }

    public List<AppEntry> getUnrestorableApps() {
        return mEngine.getUnrestorableApps();
    }

    public JSONArray getHistory() {
        return mStore.loadHistory();
    }

    public void clearHistory() {
        mStore.clearHistory();
    }

    public long getUsedSpace() {
        return mStaging.getUsedSpace();
    }

    // === Host ===
    public void setHost(Host host) {
        mHost = host;
        mPostponed = false;
        mHandler.post(() -> {
            if (mHost != host) return;
            if (mConfirmationShown && mPendingConfirmation == null) {
                // We are back in the foreground, so the dialog must have been closed
                mConfirmationShown = false;
                if (mWork != null) mWork.onConfirmationClosed();
            }
            showPendingConfirmation();
            // Results are always delivered before we are resumed. There won't be one any more.
            mConnecting = false;
            RebuildOperation op = mEngine.getOperation();
            if (!mBusy && op != null && op.state == RebuildState.PROVISIONING) onProvisioningResult(false);
            advance();
        });
        queueUpdate();
    }

    public void removeHost(Host host) {
        if (mHost == host) mHost = null;
    }

    private void queueUpdate() {
        if (mUpdateQueued || mHost == null) return;
        mUpdateQueued = true;
        mHandler.postDelayed(() -> {
            mUpdateQueued = false;
            if (mHost != null) mHost.onRebuildUpdated();
        }, 50);
    }

    private final AtomicBoolean mEngineUpdateQueued = new AtomicBoolean();

    // On arbitrary threads, and possibly thousands of times per second
    private void onEngineUpdate() {
        if (mEngineUpdateQueued.compareAndSet(false, true)) {
            mHandler.post(() -> {
                mEngineUpdateQueued.set(false);
                queueUpdate();
            });
        }
    }

    private interface Job {
        void run() throws RebuildEngine.RebuildException, IOException;
    }

    // Run something on the engine's thread, unless there is something running already
    private boolean execute(Job job) {
        if (mBusy) return false;
        mBusy = true;
        mError = RebuildError.NONE;
        queueUpdate();
        mExecutor.execute(() -> {
            RebuildError error = RebuildError.NONE;
            boolean disconnected = false;
            try {
                job.run();
            } catch (RebuildEngine.RebuildException e) {
                error = e.error;
            } catch (IOException e) {
                disconnected = true;
            }
            RebuildError finalError = error;
            boolean finalDisconnected = disconnected;
            mHandler.post(() -> {
                mBusy = false;
                mError = finalError;
                if (finalDisconnected) mWork = null;
                queueUpdate();
                if (finalError == RebuildError.NONE) advance();
            });
        });
        return true;
    }

    // === Connection ===
    public boolean isConnected() {
        return mWork != null && mWork.isAlive();
    }

    public RemoteWorkProfile getWorkProfile() {
        return mWork;
    }

    // null if the connection could not be established
    public void onWorkProfileConnected(IBinder shelterService) {
        mConnecting = false;
        mWork = null;
        if (shelterService != null) {
            try {
                mWork = new RemoteWorkProfile(mContext, shelterService,
                        (confirmation) -> mHandler.post(() -> {
                            mPendingConfirmation = confirmation;
                            showPendingConfirmation();
                        }));
                AuthenticationUtility.confirmKey();
            } catch (IOException e) {
                // Handled below
            }
        }
        if (mWork == null) {
            mError = RebuildError.WORK_PROFILE_UNAVAILABLE;
            mContinue = false;
            queueUpdate();
        } else {
            mError = RebuildError.NONE;
            queueUpdate();
            advance();
        }
    }

    // Returns true if connected right now. If not, advance() will be called once we are.
    private boolean ensureConnected() {
        if (isConnected()) return true;
        if (mHost != null && !mConnecting) {
            if (mConnectionAttempts >= MAX_CONNECTION_ATTEMPTS) {
                mError = RebuildError.WORK_PROFILE_UNAVAILABLE;
                mContinue = false;
                queueUpdate();
                return false;
            }
            mConnectionAttempts++;
            mConnecting = true;
            mHost.connectWorkProfile();
        }
        return false;
    }

    private void showPendingConfirmation() {
        if (mPendingConfirmation == null || mHost == null) return;
        if (mHost.confirmInstallation(mPendingConfirmation)) {
            mPendingConfirmation = null;
            mConfirmationShown = true;
        }
    }

    // === Actions by the user ===
    public void loadPreview() {
        mConnectionAttempts = 0;
        mPreview = null;
        mError = RebuildError.NONE;
        advance();
    }

    public void prepare(RebuildOptions options, boolean rememberSelection) {
        RemoteWorkProfile work = mWork;
        if (work == null || mDamaged) return;
        LocalStorageManager.getInstance().setBoolean(
                LocalStorageManager.PREF_REBUILD_FORGET_SELECTION, !rememberSelection);
        execute(() -> {
            mEngine.prepare(work, options);
            if (!rememberSelection) {
                LocalStorageManager.getInstance().remove(LocalStorageManager.PREF_REBUILD_EXCLUDED_APPS);
            }
        });
    }

    public void cancelPreparation() {
        RebuildOperation op = mEngine.getOperation();
        if (op == null || !op.state.isBeforeRemoval()) return;
        mEngine.requestCancel();
        if (!mBusy) discard();
    }

    // The user has read the warning and pressed the button
    public void confirmRemoval(String operationId, boolean acceptPartial) {
        RemoteWorkProfile work = mWork;
        if (work == null) {
            mError = RebuildError.WORK_PROFILE_UNAVAILABLE;
            queueUpdate();
            return;
        }
        if (execute(() -> mEngine.confirmRemoval(work, operationId, acceptPartial))) {
            mContinue = true;
            mConnectionAttempts = 0;
        }
    }

    // Resume, or retry whatever did not work
    public void resume() {
        mContinue = true;
        mConnectionAttempts = 0;
        mConnecting = false;
        mError = RebuildError.NONE;
        RebuildOperation op = mEngine.getOperation();
        if (op == null) return;
        if (op.state == RebuildState.AWAITING_PROVISIONING) {
            provision();
        } else if (op.state == RebuildState.PARTIALLY_COMPLETED) {
            restore();
        } else {
            advance();
        }
        queueUpdate();
    }

    public void discard() {
        if (mBusy) return;
        mContinue = false;
        mPreview = null;
        execute(mEngine::discard);
    }

    public void clear() {
        if (mBusy || mEngine.hasActiveOperation()) return;
        mEngine.clear();
        mDamaged = false;
        mContinue = false;
        mPreview = null;
        loadPreview();
    }

    // === Progress ===
    public void onProvisioningResult(boolean accepted) {
        if (!execute(() -> mEngine.onProvisioningResult(accepted))) {
            mHandler.postDelayed(() -> onProvisioningResult(accepted), 100);
        }
    }

    private void provision() {
        execute(() -> {
            mEngine.beginProvisioning();
            mHandler.post(() -> {
                if (mHost == null || !mHost.startProvisioning()) onProvisioningResult(false);
            });
        });
    }

    private void restore() {
        if (!ensureConnected()) return;
        RemoteWorkProfile work = mWork;
        execute(() -> {
            mEngine.restore(work);
            mHandler.post(() -> mConnectionAttempts = 0);
        });
    }

    // Find out where we are, and do whatever can be done without asking the user. Called after
    // every change, and harmless if there is nothing to do.
    private void advance() {
        mHandler.removeCallbacks(mPoll);
        // Will be called again once that is finished
        if (mBusy) return;
        RebuildState oldState = mEngine.hasActiveOperation() ? mEngine.getOperation().state : null;
        RebuildError oldError = mError;
        // Does not count as busy: nothing the user does may get lost because of this
        mExecutor.execute(() -> {
            RebuildError error = RebuildError.NONE;
            boolean canProvision = false;
            try {
                mEngine.reconcile();
                canProvision = mEngine.canProvision();
            } catch (RebuildEngine.RebuildException e) {
                error = e.error;
            }
            RebuildError finalError = error;
            boolean finalCanProvision = canProvision;
            mHandler.post(() -> {
                if (mBusy) return;
                if (finalError != RebuildError.NONE) mError = finalError;
                else if (mError == RebuildError.NONE) decide(finalCanProvision);
                // This happens every second while waiting. Don't bother screen readers with it.
                RebuildState newState = mEngine.hasActiveOperation() ? mEngine.getOperation().state : null;
                if (newState != oldState || mError != oldError) queueUpdate();
            });
        });
    }

    private void decide(boolean canProvision) {
        // Nothing to be done in the background; setHost() will bring us back here
        if (mHost == null) return;
        RebuildOperation op = mEngine.getOperation();
        if (op == null || op.state.isFinished() || op.state.isBeforeRemoval()) {
            if (mDamaged) return;
            boolean needsPreview = (op == null || op.state.isFinished()) && mPreview == null;
            // Needed for the final confirmation as well
            if ((op == null || op.state != RebuildState.COMPLETED) && ensureConnected() && needsPreview) {
                RemoteWorkProfile work = mWork;
                execute(() -> {
                    List<AppEntry> apps = mEngine.preview(work);
                    mHandler.post(() -> mPreview = apps);
                });
            }
        } else if (op.state.isRemovalPending()) {
            mHandler.postDelayed(mPoll, POLL_INTERVAL);
        } else if (op.state == RebuildState.RECOVERY_REQUIRED) {
            // In case the user is removing the profile in Settings next to us
            mHandler.postDelayed(mPoll, POLL_INTERVAL);
        } else if (op.state == RebuildState.AWAITING_PROVISIONING) {
            if (!mContinue || op.error != RebuildError.NONE) return;
            // It takes a moment until Android has finished cleaning up
            if (canProvision) provision();
            else mHandler.postDelayed(mPoll, POLL_INTERVAL);
        } else if (op.state == RebuildState.WAITING_FOR_PROFILE_READY || op.state.isRestoring()) {
            if (!mContinue && !op.options.continueAutomatically) return;
            if (mPlatform.isShelterProfileAvailable()) restore();
            else mHandler.postDelayed(mPoll, POLL_INTERVAL);
        }
    }
}
