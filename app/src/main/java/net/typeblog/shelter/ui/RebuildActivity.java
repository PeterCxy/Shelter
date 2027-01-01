package net.typeblog.shelter.ui;

import android.app.ActivityOptions;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.IntentSender;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.provider.Settings;
import android.text.Html;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.activity.EdgeToEdge;
import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import net.typeblog.shelter.BuildConfig;
import net.typeblog.shelter.R;
import net.typeblog.shelter.rebuild.AppEntry;
import net.typeblog.shelter.rebuild.RebuildCoordinator;
import net.typeblog.shelter.rebuild.RebuildError;
import net.typeblog.shelter.rebuild.RebuildOperation;
import net.typeblog.shelter.rebuild.RebuildOptions;
import net.typeblog.shelter.rebuild.RebuildState;
import net.typeblog.shelter.rebuild.RestorePlanner;
import net.typeblog.shelter.util.LocalStorageManager;
import net.typeblog.shelter.util.Utility;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

// Shows whatever RebuildCoordinator is doing, and does for it what only an activity can do
public class RebuildActivity extends AppCompatActivity implements RebuildCoordinator.Host {
    private final ActivityResultLauncher<Void> mProvisionProfile =
            registerForActivityResult(new SetupWizardActivity.ProfileProvisionContract(),
                    (result) -> this.mCoordinator.onProvisioningResult(result));
    private final ActivityResultLauncher<Intent> mBindWorkService =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), this::onBindResult);
    private final ActivityResultLauncher<Intent> mManageApps =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(),
                    (result) -> this.mCoordinator.loadPreview());

    private RebuildCoordinator mCoordinator;

    private TextView mHeadline;
    private TextView mError;
    private TextView mMessage;
    private ProgressBar mProgress;
    private View mOptions;
    private Button mPrimary;
    private Button mSecondary;
    private Button mTertiary;
    private AlertDialog mDialog = null;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        EdgeToEdge.enable(this);
        // Results may be delivered at any time after this
        mCoordinator = RebuildCoordinator.getInstance(this);
        super.onCreate(savedInstanceState);
        if (Utility.isProfileOwner(this)) {
            // Never run any of this inside the work profile
            finish();
            return;
        }
        setContentView(R.layout.activity_rebuild);
        setSupportActionBar(findViewById(R.id.rebuild_toolbar));
        getSupportActionBar().setDisplayHomeAsUpEnabled(true);

        mHeadline = findViewById(R.id.rebuild_headline);
        mError = findViewById(R.id.rebuild_error);
        mMessage = findViewById(R.id.rebuild_message);
        mProgress = findViewById(R.id.rebuild_progress);
        mOptions = findViewById(R.id.rebuild_options);
        mPrimary = findViewById(R.id.rebuild_button_primary);
        mSecondary = findViewById(R.id.rebuild_button_secondary);
        mTertiary = findViewById(R.id.rebuild_button_tertiary);
        ((CheckBox) findViewById(R.id.rebuild_option_remember)).setChecked(!LocalStorageManager.getInstance()
                .getBoolean(LocalStorageManager.PREF_REBUILD_FORGET_SELECTION));

        View buttons = findViewById(R.id.rebuild_buttons);
        int padding = buttons.getPaddingBottom();
        ViewCompat.setOnApplyWindowInsetsListener(buttons, (v, windowInsets) -> {
            Insets insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(v.getPaddingLeft(), v.getPaddingTop(), v.getPaddingRight(), padding + insets.bottom);
            return windowInsets;
        });

        if (savedInstanceState == null && !mCoordinator.hasActiveOperation()
                && (mCoordinator.getOperation() != null || mCoordinator.getPreview() != null)) {
            // The result of the last one has been seen already
            mCoordinator.clear();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        mCoordinator.setHost(this);
        render();
    }

    @Override
    protected void onPause() {
        super.onPause();
        mCoordinator.removeHost(this);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (mDialog != null) mDialog.dismiss();
    }

    @Override
    public boolean onSupportNavigateUp() {
        getOnBackPressedDispatcher().onBackPressed();
        return true;
    }

    @Override
    public void finish() {
        mCoordinator.postpone();
        if (isTaskRoot() && mCoordinator.isConnected() && !mCoordinator.isBusy()) {
            // There is no MainActivity to do this for us
            Utility.killShelterServices(null, mCoordinator.getWorkProfile().getShelterService());
        }
        super.finish();
    }

    private void goToMainActivity() {
        mCoordinator.postpone();
        // This also closes everything on top of it if there is one already
        startActivity(new Intent(this, MainActivity.class));
        if (!isFinishing()) super.finish();
    }

    // === RebuildCoordinator.Host ===
    @Override
    public void connectWorkProfile() {
        Intent intent = new Intent(DummyActivity.START_SERVICE);
        intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION);
        try {
            Utility.transferIntentToProfile(this, intent);
            mBindWorkService.launch(intent);
        } catch (IllegalStateException | ActivityNotFoundException e) {
            mCoordinator.onWorkProfileConnected(null);
        }
    }

    private void onBindResult(ActivityResult result) {
        Bundle extra = result.getData() == null ? null : result.getData().getBundleExtra("extra");
        IBinder binder = result.getResultCode() == RESULT_OK && extra != null ? extra.getBinder("service") : null;
        mCoordinator.onWorkProfileConnected(binder);
    }

    @Override
    public boolean startProvisioning() {
        try {
            mProvisionProfile.launch(null);
            return true;
        } catch (ActivityNotFoundException e) {
            return false;
        }
    }

    @Override
    public boolean confirmInstallation(PendingIntent confirmation) {
        Bundle options = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // We are in the foreground, as opposed to the creator of the PendingIntent
            options = ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(
                            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                    .toBundle();
        }
        try {
            startIntentSender(confirmation.getIntentSender(), null, 0, 0, 0, options);
            return true;
        } catch (IntentSender.SendIntentException e) {
            return false;
        }
    }

    @Override
    public void onRebuildUpdated() {
        render();
    }

    // === UI ===
    private void setButton(Button button, int text, Runnable action) {
        button.setVisibility(View.VISIBLE);
        button.setText(text);
        button.setEnabled(!mCoordinator.isBusy());
        button.setOnClickListener((v) -> {
            // Repeated clicks have no effect until there has been an update
            button.setEnabled(false);
            action.run();
        });
    }

    private void showProgress(int headline, int message) {
        mHeadline.setText(headline);
        mMessage.setText(message == 0 ? "" : getString(message));
        mProgress.setVisibility(View.VISIBLE);
        mProgress.setIndeterminate(true);
    }

    private void setProgress(long done, long total) {
        if (total <= 0) return;
        mProgress.setIndeterminate(false);
        mProgress.setProgress((int) (1000 * Math.min(done, total) / total));
    }

    private void render() {
        if (isFinishing() || mHeadline == null) return;
        mProgress.setVisibility(View.GONE);
        mOptions.setVisibility(View.GONE);
        mPrimary.setVisibility(View.GONE);
        mSecondary.setVisibility(View.GONE);
        mTertiary.setVisibility(View.GONE);

        RebuildOperation op = mCoordinator.getOperation();
        RebuildState state = op == null ? RebuildState.IDLE : op.state;
        RebuildError error = mCoordinator.getError();
        mError.setVisibility(error == RebuildError.NONE ? View.GONE : View.VISIBLE);
        mError.setText(describe(error));

        boolean working = mCoordinator.isBusy() || state.isRemovalPending() || state.isRestoring();
        if (working) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        if (mCoordinator.isDamaged()) {
            mHeadline.setText(R.string.rebuild_failed);
            mError.setVisibility(View.VISIBLE);
            mError.setText(R.string.rebuild_error_damaged_state);
            mMessage.setText("");
            setButton(mPrimary, R.string.rebuild_button_start_over, mCoordinator::clear);
            return;
        }

        switch (state) {
            case IDLE:
                renderPreview(error);
                break;
            case SCANNING:
            case PREPARING_SNAPSHOT:
            case STAGING_APPLICATIONS:
            case VERIFYING_SNAPSHOT:
                renderPreparation(op, state);
                break;
            case AWAITING_CONFIRMATION:
                renderReady(op, error);
                break;
            case REMOVAL_REQUESTED:
            case WAITING_FOR_REMOVAL:
                showProgress(R.string.rebuild_removing, 0);
                break;
            case RECOVERY_REQUIRED:
                mHeadline.setText(R.string.rebuild_recovery);
                mMessage.setText(R.string.rebuild_recovery_text);
                setButton(mPrimary, R.string.rebuild_button_open_settings, this::openSettings);
                // Still possible here, because the profile has not been deleted
                setButton(mSecondary, R.string.rebuild_button_discard, this::confirmDiscard);
                break;
            case PROFILE_REMOVED:
            case AWAITING_PROVISIONING:
            case PROVISIONING:
                if (mCoordinator.isBusy() || (error == RebuildError.NONE && op.stateSince > 0
                        && state != RebuildState.AWAITING_PROVISIONING)) {
                    showProgress(R.string.rebuild_provisioning, R.string.rebuild_provisioning_text);
                } else {
                    mHeadline.setText(R.string.rebuild_provisioning);
                    mMessage.setText(R.string.rebuild_provisioning_text);
                    if (error == RebuildError.PROVISIONING_NOT_ALLOWED) {
                        setButton(mTertiary, R.string.rebuild_button_open_settings, this::openSettings);
                    }
                    setButton(mPrimary, R.string.rebuild_button_resume, mCoordinator::resume);
                    setButton(mSecondary, R.string.rebuild_button_discard, this::confirmDiscard);
                }
                break;
            case WAITING_FOR_PROFILE_READY:
                showProgress(R.string.rebuild_connecting, R.string.rebuild_connecting_text);
                renderInterrupted(op, error);
                break;
            case RESTORING_APPLICATIONS:
                renderRestoring(op);
                renderInterrupted(op, error);
                break;
            case RESTORING_SETTINGS:
                showProgress(R.string.rebuild_restoring_settings, 0);
                renderInterrupted(op, error);
                break;
            case VERIFYING_RESTORE:
                showProgress(R.string.rebuild_verifying_restore, 0);
                renderInterrupted(op, error);
                break;
            case COMPLETED:
            case PARTIALLY_COMPLETED:
                renderResult(op);
                break;
            case CANCELLED:
                mHeadline.setText(R.string.rebuild_cancelled);
                mMessage.setText("");
                setButton(mPrimary, R.string.rebuild_button_finish, this::goToMainActivity);
                setButton(mSecondary, R.string.rebuild_button_start_over, mCoordinator::clear);
                break;
            case FAILED:
                mHeadline.setText(R.string.rebuild_failed);
                mMessage.setText(R.string.rebuild_failed_text);
                setButton(mPrimary, R.string.rebuild_button_start_over, mCoordinator::clear);
                setButton(mSecondary, R.string.rebuild_button_finish, this::goToMainActivity);
                break;
        }
    }

    private void renderPreview(RebuildError error) {
        List<AppEntry> apps = mCoordinator.getPreview();
        if (apps == null) {
            showProgress(R.string.rebuild_scanning, 0);
            if (error != RebuildError.NONE) {
                mProgress.setVisibility(View.GONE);
                setButton(mPrimary, R.string.rebuild_button_retry, mCoordinator::loadPreview);
            }
            return;
        }

        int clone = 0, staged = 0, system = 0, manual = 0, excluded = 0;
        for (AppEntry app : apps) {
            if (!app.selected) excluded++;
            else if (app.strategy == AppEntry.Strategy.CLONE_PERSONAL) clone++;
            else if (app.strategy == AppEntry.Strategy.STAGED_APK) staged++;
            else if (app.strategy == AppEntry.Strategy.SYSTEM_APP) system++;
            else manual++;
        }
        List<String> lines = new ArrayList<>();
        lines.add(getString(R.string.rebuild_summary_detected, apps.size()));
        if (clone > 0) lines.add(getString(R.string.rebuild_summary_clone, clone));
        if (staged > 0) lines.add(getString(R.string.rebuild_summary_staged, staged));
        if (system > 0) lines.add(getString(R.string.rebuild_summary_system, system));
        if (manual > 0) lines.add(getString(R.string.rebuild_summary_manual, manual));
        if (excluded > 0) lines.add(getString(R.string.rebuild_summary_excluded, excluded));
        lines.add("");
        lines.add(getString(R.string.rebuild_summary_storage,
                Formatter.formatShortFileSize(this, RestorePlanner.stagingSize(apps))));
        if (clone + staged > 0) {
            lines.add("");
            lines.add(getString(R.string.rebuild_summary_prompts, clone + staged));
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lines.add("");
            lines.add(getString(R.string.rebuild_summary_invisible));
        }

        mHeadline.setText(R.string.rebuild);
        mMessage.setText(TextUtils.join("\n", lines));
        mOptions.setVisibility(View.VISIBLE);
        setButton(mPrimary, R.string.rebuild_button_prepare, () -> prepare(false));
        setButton(mSecondary, R.string.rebuild_manage_apps, this::manageApps);
        if (BuildConfig.DEBUG) setButton(mTertiary, R.string.rebuild_button_dry_run, () -> prepare(true));
    }

    private boolean isChecked(int id) {
        return ((CheckBox) findViewById(id)).isChecked();
    }

    private void prepare(boolean dryRun) {
        RebuildOptions options = new RebuildOptions();
        options.restoreApps = isChecked(R.id.rebuild_option_apps);
        options.restoreFrozen = isChecked(R.id.rebuild_option_frozen);
        options.restoreSettings = isChecked(R.id.rebuild_option_settings);
        options.continueAutomatically = isChecked(R.id.rebuild_option_continue);
        options.dryRun = dryRun;
        mCoordinator.prepare(options, isChecked(R.id.rebuild_option_remember));
    }

    private void manageApps() {
        if (!mCoordinator.isConnected()) {
            mCoordinator.loadPreview();
            return;
        }
        mManageApps.launch(AppSelectActivity.createIntent(this, AppSelectActivity.MODE_REBUILD,
                mCoordinator.getWorkProfile().getShelterService().asBinder()));
    }

    private void renderPreparation(RebuildOperation op, RebuildState state) {
        if (!mCoordinator.isBusy()) {
            // Shelter was killed in the middle of it. Nothing has happened to the profile.
            mHeadline.setText(R.string.rebuild_preparing);
            mMessage.setText(R.string.rebuild_failed_text);
            setButton(mPrimary, R.string.rebuild_button_prepare_again, () -> prepareAgain(op));
            setButton(mSecondary, R.string.rebuild_button_cancel, mCoordinator::cancelPreparation);
            return;
        }
        showProgress(state == RebuildState.VERIFYING_SNAPSHOT
                ? R.string.rebuild_verifying_backup : R.string.rebuild_preparing, 0);
        if (state == RebuildState.STAGING_APPLICATIONS) {
            setProgress(mCoordinator.getBytesDone(), mCoordinator.getBytesTotal());
            if (mCoordinator.getCurrentApp() != null) {
                mMessage.setText(getString(R.string.rebuild_progress_app, mCoordinator.getCurrentApp()));
            }
        }
        setButton(mSecondary, R.string.rebuild_button_cancel, mCoordinator::cancelPreparation);
        mSecondary.setEnabled(true);
    }

    private void prepareAgain(RebuildOperation op) {
        if (mCoordinator.isConnected()) {
            mCoordinator.prepare(op.options, isChecked(R.id.rebuild_option_remember));
        } else {
            // Connects first
            mCoordinator.resume();
        }
    }

    private void renderReady(RebuildOperation op, RebuildError error) {
        if (mCoordinator.isBusy()) {
            showProgress(R.string.rebuild_verifying_backup, 0);
            return;
        }
        if (op.options.dryRun) {
            mHeadline.setText(R.string.rebuild_dry_run_ready);
            mMessage.setText(getString(R.string.rebuild_dry_run_text) + "\n\n" + describeTimings(op));
            setButton(mPrimary, R.string.rebuild_button_finish, mCoordinator::discard);
            return;
        }
        mHeadline.setText(R.string.rebuild_ready);
        String message = getString(R.string.rebuild_ready_text);
        String lost = describeLostApps(op);
        mMessage.setText(lost.isEmpty() ? message : message + "\n\n" + lost);
        if (error == RebuildError.NONE && mCoordinator.isConnected()) {
            setButton(mPrimary, R.string.rebuild_button_delete, () -> confirmRemoval(op));
        } else if (error == RebuildError.WORK_PROFILE_UNAVAILABLE) {
            setButton(mPrimary, R.string.rebuild_button_retry, mCoordinator::resume);
        } else if (error == RebuildError.WIPE_POLICY_NOT_GRANTED) {
            // Removing it by hand is just as good: we will notice
            setButton(mPrimary, R.string.rebuild_button_open_settings, this::openSettings);
        }
        setButton(mTertiary, R.string.rebuild_button_prepare_again, () -> prepareAgain(op));
        setButton(mSecondary, R.string.rebuild_button_cancel, mCoordinator::cancelPreparation);
    }

    private String describeLostApps(RebuildOperation op) {
        List<String> lines = new ArrayList<>();
        for (AppEntry app : mCoordinator.getUnrestorableApps()) {
            lines.add("\u2022 " + app.label + " (" + getString(describe(app.reason)) + ")");
        }
        if (!lines.isEmpty()) lines.add(0, getString(R.string.rebuild_confirm_unrestorable));
        List<String> excluded = new ArrayList<>();
        for (AppEntry app : op.apps) {
            // System apps come with the new profile anyway
            if (!app.selected && !app.system) excluded.add("\u2022 " + app.label);
        }
        if (!excluded.isEmpty()) {
            if (!lines.isEmpty()) lines.add("");
            lines.add(getString(R.string.rebuild_confirm_excluded));
            lines.addAll(excluded);
        }
        return TextUtils.join("\n", lines);
    }

    private void showDialog(AlertDialog.Builder builder) {
        if (mDialog != null) mDialog.dismiss();
        builder.setOnDismissListener((dialog) -> render());
        mDialog = builder.show();
    }

    private void confirmRemoval(RebuildOperation op) {
        boolean partial = !mCoordinator.getUnrestorableApps().isEmpty();
        String message = getString(R.string.rebuild_confirm);
        String lost = describeLostApps(op);
        if (!lost.isEmpty()) message += "\n\n" + lost;
        if (Utility.isMIUI()) message += "\n\n" + Html.fromHtml(
                getString(R.string.miui_cannot_clone), Html.FROM_HTML_MODE_LEGACY);

        TextView text = new TextView(this);
        text.setText(message);
        text.setTextColor(getColor(R.color.colorTextPrimary));
        CheckBox accept = new CheckBox(this);
        accept.setText(R.string.rebuild_confirm_accept_partial);
        accept.setVisibility(partial ? View.VISIBLE : View.GONE);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (24 * getResources().getDisplayMetrics().density);
        content.setPadding(padding, padding / 2, padding, 0);
        content.addView(text);
        content.addView(accept);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);

        showDialog(new AlertDialog.Builder(this)
                .setTitle(R.string.rebuild_confirm_title)
                .setView(scroll)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.rebuild_confirm_button,
                        (dialog, which) -> mCoordinator.confirmRemoval(op.id, accept.isChecked())));
        Button delete = mDialog.getButton(AlertDialog.BUTTON_POSITIVE);
        delete.setEnabled(!partial);
        accept.setOnCheckedChangeListener((v, checked) -> delete.setEnabled(checked));
    }

    private void confirmDiscard() {
        showDialog(new AlertDialog.Builder(this)
                .setMessage(R.string.rebuild_discard_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.rebuild_button_discard, (dialog, which) -> mCoordinator.discard()));
    }

    private void openSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_SYNC_SETTINGS));
        } catch (ActivityNotFoundException e) {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
    }

    private void renderRestoring(RebuildOperation op) {
        showProgress(R.string.rebuild_restoring_apps, 0);
        int total = op.apps.size();
        int done = total - op.countStatus(AppEntry.Status.PENDING, AppEntry.Status.INSTALLING);
        setProgress(done, total);
        String message = getString(R.string.rebuild_progress_apps, done, total);
        if (mCoordinator.getCurrentApp() != null) {
            message += "\n" + getString(R.string.rebuild_progress_app, mCoordinator.getCurrentApp());
        }
        mMessage.setText(message + "\n\n" + getString(R.string.rebuild_restoring_apps_text));
    }

    // For all states in which there should be something going on
    private void renderInterrupted(RebuildOperation op, RebuildError error) {
        if (mCoordinator.isBusy()) return;
        if (error == RebuildError.NONE && op.options.continueAutomatically) return;
        mProgress.setVisibility(View.GONE);
        setButton(mPrimary, R.string.rebuild_button_resume, mCoordinator::resume);
        setButton(mSecondary, R.string.rebuild_button_discard, this::confirmDiscard);
    }

    private void renderResult(RebuildOperation op) {
        if (mCoordinator.isBusy()) {
            showProgress(R.string.rebuild_restoring_apps, 0);
            return;
        }
        boolean partial = op.state == RebuildState.PARTIALLY_COMPLETED;
        List<String> lines = new ArrayList<>();
        addResult(lines, op, R.string.rebuild_result_restored, AppEntry.Status.RESTORED, AppEntry.Status.ALREADY_PRESENT);
        addResult(lines, op, R.string.rebuild_result_skipped, AppEntry.Status.SKIPPED);
        addResult(lines, op, R.string.rebuild_result_manual, AppEntry.Status.NEEDS_MANUAL_INSTALL);
        addResult(lines, op, R.string.rebuild_result_failed, AppEntry.Status.FAILED);
        if (op.options.restoreSettings) {
            lines.add(getString(op.settingsRestored
                    ? R.string.rebuild_result_settings : R.string.rebuild_result_settings_not));
            if (op.settings.optBoolean(LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER)
                    || op.settings.optBoolean(LocalStorageManager.PREF_DONT_FREEZE_FOREGROUND)) {
                lines.add(getString(R.string.rebuild_result_permissions));
            }
            lines.add("");
        }
        lines.add(describeTimings(op));

        mHeadline.setText(partial ? R.string.rebuild_partially_completed : R.string.rebuild_completed);
        mMessage.setText(TextUtils.join("\n", lines));
        if (partial && op.countStatus(AppEntry.Status.FAILED) == 0) {
            // Everything that is left is up to the user, and no saved files are needed for that
            setButton(mPrimary, R.string.rebuild_button_finish, () -> {
                mCoordinator.discard();
                goToMainActivity();
            });
            setButton(mSecondary, R.string.rebuild_button_retry, mCoordinator::resume);
        } else if (partial) {
            setButton(mPrimary, R.string.rebuild_button_retry_failed, mCoordinator::resume);
            setButton(mSecondary, R.string.rebuild_button_later, this::goToMainActivity);
            setButton(mTertiary, R.string.rebuild_button_discard, this::confirmDiscard);
        } else {
            setButton(mPrimary, R.string.rebuild_button_finish, () -> {
                goToMainActivity();
                mCoordinator.clear();
            });
        }
    }

    private void addResult(List<String> lines, RebuildOperation op, int title, AppEntry.Status... statuses) {
        int count = op.countStatus(statuses);
        if (count == 0) return;
        lines.add(getString(title, count));
        for (AppEntry app : op.apps) {
            for (AppEntry.Status status : statuses) {
                if (app.status != status) continue;
                String detail = app.statusDetail;
                if (status == AppEntry.Status.NEEDS_MANUAL_INSTALL) detail = getString(describe(app.reason));
                lines.add("\u2022 " + app.label + (detail.isEmpty() ? "" : " (" + detail + ")"));
            }
        }
        lines.add("");
    }

    private static String seconds(long millis) {
        return String.format(Locale.getDefault(), "%.1f", millis / 1000.0);
    }

    private String describeTimings(RebuildOperation op) {
        long total = 0, android = 0;
        StringBuilder details = new StringBuilder();
        for (Map.Entry<String, Long> e : op.timings.entrySet()) {
            total += e.getValue();
            if (RebuildOperation.ANDROID_PHASES.contains(e.getKey())) android += e.getValue();
            details.append("\n").append(e.getKey()).append(": ").append(e.getValue()).append(" ms");
        }
        String ret = getString(R.string.rebuild_result_time, seconds(total), seconds(android));
        return BuildConfig.DEBUG ? ret + "\n" + details : ret;
    }

    private static int describe(AppEntry.Reason reason) {
        switch (reason) {
            case SPLITS_INCOMPLETE:
                return R.string.rebuild_reason_splits;
            case SIGNATURE_MISMATCH:
            case SIGNATURE_UNKNOWN:
                return R.string.rebuild_reason_signature;
            case TARGET_SDK_TOO_OLD:
                return R.string.rebuild_reason_target_sdk;
            default:
                return R.string.rebuild_reason_not_readable;
        }
    }

    private String describe(RebuildError error) {
        switch (error) {
            case NONE:
                return "";
            case WORK_PROFILE_UNAVAILABLE:
                return getString(R.string.rebuild_error_unavailable);
            case NOT_A_SHELTER_PROFILE:
                return getString(R.string.rebuild_error_not_shelter);
            case INSUFFICIENT_STORAGE:
                return getString(R.string.rebuild_error_storage);
            case STAGING_FAILED:
                return getString(R.string.rebuild_error_staging);
            case STATE_NOT_SAVED:
                return getString(R.string.rebuild_error_not_saved);
            case SNAPSHOT_OUTDATED:
            case NOT_CONFIRMABLE:
                return getString(R.string.rebuild_error_outdated);
            case SNAPSHOT_DAMAGED:
                return getString(R.string.rebuild_error_damaged);
            case WIPE_POLICY_NOT_GRANTED:
                return getString(R.string.rebuild_error_policy);
            case REMOVAL_NOT_OBSERVED:
                return getString(R.string.rebuild_error_not_observed);
            case PROVISIONING_NOT_ALLOWED:
                return getString(R.string.rebuild_error_provisioning_not_allowed);
            case PROVISIONING_CANCELLED:
                return getString(R.string.rebuild_error_provisioning_cancelled);
            case PROFILE_NOT_READY:
                return getString(R.string.rebuild_error_not_ready);
            default:
                return getString(R.string.rebuild_error_refused, error.name());
        }
    }
}
