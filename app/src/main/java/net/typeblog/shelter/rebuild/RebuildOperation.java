package net.typeblog.shelter.rebuild;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

// One rebuild, including the snapshot of the old profile. Lives in the personal profile only.
public class RebuildOperation {
    public static final int VERSION = 1;

    // Names of measured phases. The ones in ANDROID_PHASES are spent waiting for the system or
    // for the user, and are not something we could ever make faster.
    public static final String TIME_SCAN = "scan";
    public static final String TIME_SNAPSHOT = "snapshot";
    public static final String TIME_STAGING = "staging";
    public static final String TIME_VERIFY = "verify";
    public static final String TIME_REMOVAL = "removal";
    public static final String TIME_PROVISIONING = "provisioning";
    public static final String TIME_INSTALL_COPY = "install_copy";
    public static final String TIME_INSTALL_SYSTEM = "install_system";
    public static final String TIME_SETTINGS = "settings";
    public static final List<String> ANDROID_PHASES = Arrays.asList(
            TIME_REMOVAL, TIME_PROVISIONING, TIME_INSTALL_SYSTEM);

    public String id;
    public long createdAt;
    public RebuildState state = RebuildState.IDLE;
    public RebuildError error = RebuildError.NONE;
    // When the current state was entered; wall clock because it must survive reboots
    public long stateSince;

    // User serial numbers are never reused on a device, as opposed to user IDs
    public long oldProfileSerial = -1;
    public String oldInstanceId;
    public long newProfileSerial = -1;
    public String newInstanceId;

    public RebuildOptions options = new RebuildOptions();
    public boolean snapshotVerified;
    public long consentAt;
    public boolean settingsRestored;
    public long finishedAt;

    // The UI reads these while the engine is working
    public final List<AppEntry> apps = new CopyOnWriteArrayList<>();
    public JSONObject settings = new JSONObject();
    public final Map<String, Long> timings = new ConcurrentHashMap<>();

    public void addTiming(String phase, long millis) {
        Long old = timings.get(phase);
        timings.put(phase, (old == null ? 0 : old) + Math.max(0, millis));
    }

    public AppEntry findApp(String packageName) {
        for (AppEntry app : apps) {
            if (app.packageName.equals(packageName)) return app;
        }
        return null;
    }

    public int countStatus(AppEntry.Status... statuses) {
        int ret = 0;
        for (AppEntry app : apps) {
            for (AppEntry.Status status : statuses) {
                if (app.status == status) ret++;
            }
        }
        return ret;
    }

    public JSONObject toJson() throws JSONException {
        JSONArray appsArray = new JSONArray();
        for (AppEntry app : apps) appsArray.put(app.toJson());
        JSONObject timingsJson = new JSONObject();
        for (Map.Entry<String, Long> e : timings.entrySet()) timingsJson.put(e.getKey(), e.getValue());
        return new JSONObject()
                .put("version", VERSION)
                .put("id", id)
                .put("createdAt", createdAt)
                .put("state", state.name())
                .put("error", error.name())
                .put("stateSince", stateSince)
                .put("oldProfileSerial", oldProfileSerial)
                .put("oldInstanceId", oldInstanceId)
                .put("newProfileSerial", newProfileSerial)
                .put("newInstanceId", newInstanceId)
                .put("options", options.toJson())
                .put("snapshotVerified", snapshotVerified)
                .put("consentAt", consentAt)
                .put("settingsRestored", settingsRestored)
                .put("finishedAt", finishedAt)
                .put("apps", appsArray)
                .put("settings", settings)
                .put("timings", timingsJson);
    }

    public static RebuildOperation fromJson(JSONObject json) throws JSONException {
        if (json.getInt("version") != VERSION) {
            throw new JSONException("Unsupported snapshot version");
        }
        RebuildOperation ret = new RebuildOperation();
        ret.id = json.getString("id");
        if (!ret.id.matches("[0-9a-f-]{36}")) throw new JSONException("Invalid operation ID");
        ret.createdAt = json.getLong("createdAt");
        try {
            ret.state = RebuildState.valueOf(json.getString("state"));
        } catch (IllegalArgumentException e) {
            throw new JSONException("Unknown state");
        }
        ret.error = RebuildError.parse(json.optString("error"));
        ret.stateSince = json.getLong("stateSince");
        ret.oldProfileSerial = json.getLong("oldProfileSerial");
        ret.oldInstanceId = json.has("oldInstanceId") ? json.getString("oldInstanceId") : null;
        ret.newProfileSerial = json.getLong("newProfileSerial");
        ret.newInstanceId = json.has("newInstanceId") ? json.getString("newInstanceId") : null;
        ret.options = RebuildOptions.fromJson(json.getJSONObject("options"));
        ret.snapshotVerified = json.getBoolean("snapshotVerified");
        ret.consentAt = json.getLong("consentAt");
        ret.settingsRestored = json.getBoolean("settingsRestored");
        ret.finishedAt = json.getLong("finishedAt");
        JSONArray appsArray = json.getJSONArray("apps");
        for (int i = 0; i < appsArray.length(); i++) {
            ret.apps.add(AppEntry.fromJson(appsArray.getJSONObject(i)));
        }
        ret.settings = json.getJSONObject("settings");
        JSONObject timingsJson = json.getJSONObject("timings");
        for (Iterator<String> it = timingsJson.keys(); it.hasNext(); ) {
            String key = it.next();
            ret.timings.put(key, timingsJson.getLong(key));
        }
        return ret;
    }
}
