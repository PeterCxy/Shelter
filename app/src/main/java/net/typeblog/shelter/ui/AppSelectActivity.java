package net.typeblog.shelter.ui;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SearchView;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import net.typeblog.shelter.R;
import net.typeblog.shelter.rebuild.AppEntry;
import net.typeblog.shelter.rebuild.AppResetRunner;
import net.typeblog.shelter.rebuild.RebuildCoordinator;
import net.typeblog.shelter.rebuild.RebuildSettings;
import net.typeblog.shelter.rebuild.RemoteWorkProfile;
import net.typeblog.shelter.util.LocalStorageManager;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

// A list of applications in the work profile with checkboxes. Used for Quick Reset, and for
// choosing what a rebuild should restore.
public class AppSelectActivity extends AppCompatActivity {
    static final int MODE_QUICK_RESET = 0;
    static final int MODE_REBUILD = 1;

    // Clearing data mostly means waiting for the disk, and more doesn't help with that
    private static final int RESET_CONCURRENCY = 3;
    private static final long RESET_TIMEOUT = 30 * 1000;

    // A Quick Reset goes on if the activity is recreated in the middle of it
    private static class RunningReset {
        int finished = 0;
        int total = 0;
        long elapsed = 0;
        Map<String, AppResetRunner.Result> results = null;
    }

    // Main thread only
    private static RunningReset sReset = null;
    private static AppSelectActivity sResumed = null;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mExecutor = Executors.newFixedThreadPool(2);
    private final Adapter mAdapter = new Adapter();
    private final Set<String> mSelected = new HashSet<>();
    private List<AppEntry> mApps = null;
    private RemoteWorkProfile mWork = null;
    private int mMode;
    private String mQuery = "";

    private ProgressBar mProgress;
    private Button mButton;
    private CheckBox mRemember;

    static Intent createIntent(Context context, int mode, IBinder shelterService) {
        Bundle extras = new Bundle();
        extras.putBinder("profile_service", shelterService);
        return new Intent(context, AppSelectActivity.class).putExtra("mode", mode).putExtra("extras", extras);
    }

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        EdgeToEdge.enable(this);
        super.onCreate(savedInstanceState);
        mMode = getIntent().getIntExtra("mode", MODE_QUICK_RESET);
        setContentView(R.layout.activity_app_select);
        setSupportActionBar(findViewById(R.id.app_select_toolbar));
        getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        setTitle(mMode == MODE_QUICK_RESET ? R.string.quick_reset : R.string.rebuild_manage_apps);

        mProgress = findViewById(R.id.app_select_progress);
        mButton = findViewById(R.id.app_select_button);
        mButton.setOnClickListener((v) -> confirmReset());
        mRemember = findViewById(R.id.app_select_remember);
        RecyclerView list = findViewById(R.id.app_select_list);
        list.setLayoutManager(new LinearLayoutManager(this));
        list.setAdapter(mAdapter);
        View buttons = findViewById(R.id.app_select_buttons);
        if (mMode == MODE_REBUILD) {
            // Every change is saved immediately
            mRemember.setVisibility(View.GONE);
            mButton.setVisibility(View.GONE);
        }
        int padding = buttons.getPaddingBottom();
        ViewCompat.setOnApplyWindowInsetsListener(buttons, (v, windowInsets) -> {
            Insets insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(v.getPaddingLeft(), v.getPaddingTop(), v.getPaddingRight(), padding + insets.bottom);
            return windowInsets;
        });

        TextView description = findViewById(R.id.app_select_description);
        if (mMode == MODE_QUICK_RESET && Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            description.setText(R.string.quick_reset_unsupported);
            mProgress.setVisibility(View.INVISIBLE);
            return;
        }
        description.setText(mMode == MODE_QUICK_RESET
                ? R.string.quick_reset_desc : R.string.settings_rebuild_manage_apps_desc);
        ArrayList<String> savedSelection = savedInstanceState == null
                ? null : savedInstanceState.getStringArrayList("selected");
        Set<String> remembered = RebuildSettings.getList(LocalStorageManager.PREF_QUICK_RESET_SELECTION);
        mRemember.setChecked(savedInstanceState == null
                ? !remembered.isEmpty() : savedInstanceState.getBoolean("remember"));
        Bundle extras = getIntent().getBundleExtra("extras");
        IBinder binder = extras == null ? null : extras.getBinder("profile_service");
        mExecutor.execute(() -> load(binder, savedSelection, remembered));
    }

    private void load(IBinder binder, List<String> savedSelection, Set<String> remembered) {
        try {
            if (binder == null) throw new IOException("No service");
            RemoteWorkProfile work = new RemoteWorkProfile(this, binder, null);
            work.identify();
            List<AppEntry> apps = work.scan().apps;
            if (mMode == MODE_QUICK_RESET) apps.removeIf((app) -> !app.resettable);
            Set<String> selected = new HashSet<>();
            if (savedSelection != null) {
                selected.addAll(savedSelection);
            } else if (mMode == MODE_QUICK_RESET) {
                selected.addAll(remembered);
            } else {
                Set<String> excluded = RebuildSettings.getList(LocalStorageManager.PREF_REBUILD_EXCLUDED_APPS);
                for (AppEntry app : apps) {
                    if (!excluded.contains(app.packageName)) selected.add(app.packageName);
                }
            }
            Set<String> present = new HashSet<>();
            for (AppEntry app : apps) present.add(app.packageName);
            selected.retainAll(present);
            mHandler.post(() -> {
                mWork = work;
                mApps = apps;
                mSelected.addAll(selected);
                mAdapter.update();
                render();
            });
        } catch (IOException e) {
            mHandler.post(() -> {
                Toast.makeText(this, R.string.app_select_load_failed, Toast.LENGTH_LONG).show();
                finish();
            });
        }
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        if (mApps != null) outState.putStringArrayList("selected", new ArrayList<>(mSelected));
        outState.putBoolean("remember", mRemember.isChecked());
    }

    @Override
    protected void onResume() {
        super.onResume();
        sResumed = this;
        render();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (sResumed == this) sResumed = null;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mExecutor.shutdown();
    }

    @Override
    public boolean onSupportNavigateUp() {
        finish();
        return true;
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.app_select_menu, menu);
        SearchView searchView = (SearchView) menu.findItem(R.id.app_select_menu_search).getActionView();
        searchView.setOnQueryTextListener(new SearchView.OnQueryTextListener() {
            @Override
            public boolean onQueryTextSubmit(String query) {
                return false;
            }

            @Override
            public boolean onQueryTextChange(String newText) {
                mQuery = newText.toLowerCase(Locale.getDefault()).trim();
                mAdapter.update();
                return true;
            }
        });
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        boolean all = item.getItemId() == R.id.app_select_menu_all;
        if (!all && item.getItemId() != R.id.app_select_menu_none) return super.onOptionsItemSelected(item);
        if (mApps == null || sReset != null) return true;
        for (AppEntry app : mAdapter.mVisible) {
            // Only what matches the current search
            if (all) mSelected.add(app.packageName);
            else mSelected.remove(app.packageName);
        }
        onSelectionChanged();
        return true;
    }

    private void onSelectionChanged() {
        if (mMode == MODE_REBUILD) {
            List<String> excluded = new ArrayList<>();
            for (AppEntry app : mApps) {
                if (!mSelected.contains(app.packageName)) excluded.add(app.packageName);
            }
            LocalStorageManager.getInstance().setStringList(
                    LocalStorageManager.PREF_REBUILD_EXCLUDED_APPS, excluded.toArray(new String[0]));
        }
        mAdapter.notifyDataSetChanged();
        render();
    }

    private void render() {
        if (mMode == MODE_QUICK_RESET && sReset != null) {
            if (sReset.results != null) {
                showReport(sReset);
                sReset = null;
            } else {
                mButton.setEnabled(false);
                mButton.setText(getString(R.string.quick_reset_progress, sReset.finished, sReset.total));
                mProgress.setVisibility(View.VISIBLE);
                mProgress.setIndeterminate(false);
                mProgress.setMax(sReset.total);
                mProgress.setProgress(sReset.finished);
                return;
            }
        }
        mButton.setText(getString(R.string.quick_reset_button, mSelected.size()));
        mButton.setEnabled(!mSelected.isEmpty());
        if (mApps != null) mProgress.setVisibility(View.INVISIBLE);
    }

    private void confirmReset() {
        if (mWork == null || sReset != null || mSelected.isEmpty()) return;
        RebuildCoordinator coordinator = RebuildCoordinator.getInstance(this);
        if (coordinator.hasActiveOperation()) {
            Toast.makeText(this, R.string.app_select_rebuild_running, Toast.LENGTH_LONG).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setMessage(getString(R.string.quick_reset_confirm, mSelected.size()))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.quick_reset_confirm_button, (dialog, which) -> startReset())
                .show();
    }

    private void startReset() {
        if (sReset != null) return;
        List<String> packages = new ArrayList<>(mSelected);
        LocalStorageManager.getInstance().setStringList(LocalStorageManager.PREF_QUICK_RESET_SELECTION,
                mRemember.isChecked() ? packages.toArray(new String[0]) : new String[0]);
        RunningReset reset = new RunningReset();
        reset.total = packages.size();
        sReset = reset;
        render();

        RemoteWorkProfile work = mWork;
        Handler handler = mHandler;
        new Thread(() -> {
            long start = SystemClock.elapsedRealtime();
            Map<String, AppResetRunner.Result> results = new HashMap<>();
            try {
                results = new AppResetRunner(work, RESET_CONCURRENCY, RESET_TIMEOUT)
                        .run(packages, (finished, total) -> handler.post(() -> {
                            reset.finished = finished;
                            if (sResumed != null) sResumed.render();
                        }));
            } catch (InterruptedException e) {
                // Nobody does that
            }
            Map<String, AppResetRunner.Result> finalResults = results;
            handler.post(() -> {
                reset.elapsed = SystemClock.elapsedRealtime() - start;
                reset.results = finalResults;
                // If there is none, the next one to be resumed will show it
                if (sResumed != null) sResumed.render();
            });
        }).start();
    }

    private void showReport(RunningReset reset) {
        int succeeded = 0;
        StringBuilder failures = new StringBuilder();
        for (Map.Entry<String, AppResetRunner.Result> e : reset.results.entrySet()) {
            if (e.getValue() == AppResetRunner.Result.SUCCESS) {
                succeeded++;
                continue;
            }
            String label = e.getKey();
            if (mApps != null) {
                for (AppEntry app : mApps) if (app.packageName.equals(e.getKey())) label = app.label;
            }
            failures.append("\n\u2022 ").append(label).append(": ").append(getString(describe(e.getValue())));
        }
        String message = getString(R.string.quick_reset_done_summary, succeeded, reset.total,
                String.format(Locale.getDefault(), "%.1f", reset.elapsed / 1000.0));
        if (failures.length() > 0) message += "\n" + failures;
        new AlertDialog.Builder(this)
                .setTitle(R.string.quick_reset_done)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private static int describe(AppResetRunner.Result result) {
        switch (result) {
            case PROTECTED:
                return R.string.quick_reset_result_protected;
            case NOT_INSTALLED:
                return R.string.quick_reset_result_not_installed;
            case NOT_SUPPORTED:
                return R.string.quick_reset_result_not_supported;
            case TIMED_OUT:
                return R.string.quick_reset_result_timed_out;
            case NOT_ATTEMPTED:
                return R.string.quick_reset_result_not_attempted;
            default:
                return R.string.quick_reset_result_failed;
        }
    }

    private class Adapter extends RecyclerView.Adapter<ViewHolder> {
        private final List<AppEntry> mVisible = new ArrayList<>();
        private final Map<String, Bitmap> mIcons = new HashMap<>();

        void update() {
            mVisible.clear();
            if (mApps != null) {
                for (AppEntry app : mApps) {
                    if (app.packageName.toLowerCase(Locale.getDefault()).contains(mQuery)
                            || app.label.toLowerCase(Locale.getDefault()).contains(mQuery)) {
                        mVisible.add(app);
                    }
                }
            }
            notifyDataSetChanged();
        }

        @NonNull
        @Override
        public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new ViewHolder(LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.app_select_item, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
            holder.bind(mVisible.get(position));
        }

        @Override
        public int getItemCount() {
            return mVisible.size();
        }
    }

    private class ViewHolder extends RecyclerView.ViewHolder {
        private final ImageView mIcon;
        private final TextView mTitle;
        private final TextView mDetail;
        private final CheckBox mCheck;
        private AppEntry mApp = null;

        ViewHolder(View view) {
            super(view);
            mIcon = view.findViewById(R.id.app_select_item_icon);
            mTitle = view.findViewById(R.id.app_select_item_title);
            mDetail = view.findViewById(R.id.app_select_item_detail);
            mCheck = view.findViewById(R.id.app_select_item_check);
            view.setOnClickListener((v) -> {
                if (mApp == null || sReset != null) return;
                if (!mSelected.remove(mApp.packageName)) mSelected.add(mApp.packageName);
                onSelectionChanged();
            });
        }

        void bind(AppEntry app) {
            mApp = app;
            mTitle.setText(app.hidden ? getString(R.string.list_item_disabled, app.label) : app.label);
            mDetail.setText(app.packageName);
            mCheck.setChecked(mSelected.contains(app.packageName));
            Bitmap icon = mAdapter.mIcons.get(app.packageName);
            if (icon != null) {
                mIcon.setImageBitmap(icon);
                return;
            }
            mIcon.setImageDrawable(getPackageManager().getDefaultActivityIcon());
            int size = (int) (40 * getResources().getDisplayMetrics().density);
            if (mExecutor.isShutdown()) return;
            mExecutor.execute(() -> {
                try {
                    Bitmap loaded = mWork.loadIcon(app.packageName, size);
                    if (loaded == null) return;
                    mHandler.post(() -> {
                        mAdapter.mIcons.put(app.packageName, loaded);
                        if (mApp == app) mIcon.setImageBitmap(loaded);
                    });
                } catch (IOException e) {
                    // Keep the default icon
                }
            });
        }
    }
}
