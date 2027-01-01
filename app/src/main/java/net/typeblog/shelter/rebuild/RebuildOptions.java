package net.typeblog.shelter.rebuild;

import org.json.JSONException;
import org.json.JSONObject;

public class RebuildOptions {
    public boolean restoreApps = true;
    public boolean restoreFrozen = true;
    public boolean restoreSettings = true;
    public boolean continueAutomatically = true;
    // Goes through the whole preparation, but can never be confirmed
    public boolean dryRun = false;

    public JSONObject toJson() throws JSONException {
        return new JSONObject()
                .put("restoreApps", restoreApps)
                .put("restoreFrozen", restoreFrozen)
                .put("restoreSettings", restoreSettings)
                .put("continueAutomatically", continueAutomatically)
                .put("dryRun", dryRun);
    }

    public static RebuildOptions fromJson(JSONObject json) throws JSONException {
        RebuildOptions ret = new RebuildOptions();
        ret.restoreApps = json.getBoolean("restoreApps");
        ret.restoreFrozen = json.getBoolean("restoreFrozen");
        ret.restoreSettings = json.getBoolean("restoreSettings");
        ret.continueAutomatically = json.getBoolean("continueAutomatically");
        ret.dryRun = json.getBoolean("dryRun");
        return ret;
    }
}
