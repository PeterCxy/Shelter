package net.typeblog.shelter.rebuild;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

public class RestorePlannerTest {
    private static AppEntry app() throws Exception {
        return new FakeWorld().addApp("a.b", 1, false).entry;
    }

    private static void assertPlan(AppEntry app, RestorePlanner.PersonalApp personal, int sdk,
                                   AppEntry.Strategy strategy, AppEntry.Reason reason) {
        new RestorePlanner(sdk).plan(app, personal);
        assertEquals(strategy, app.strategy);
        assertEquals(reason, app.reason);
    }

    private static RestorePlanner.PersonalApp signedBy(String... signers) {
        return new RestorePlanner.PersonalApp(Arrays.asList(signers), 42);
    }

    @Test
    public void strategies() throws Exception {
        assertPlan(app(), null, 35, AppEntry.Strategy.STAGED_APK, AppEntry.Reason.NONE);
        assertPlan(app(), signedBy("aa"), 35, AppEntry.Strategy.CLONE_PERSONAL, AppEntry.Reason.NONE);
        AppEntry system = app();
        system.system = true;
        assertPlan(system, null, 35, AppEntry.Strategy.SYSTEM_APP, AppEntry.Reason.NONE);
    }

    @Test
    public void signatures() throws Exception {
        assertPlan(app(), signedBy("bb"), 35, AppEntry.Strategy.MANUAL, AppEntry.Reason.SIGNATURE_MISMATCH);
        assertPlan(app(), signedBy("aa", "bb"), 35, AppEntry.Strategy.MANUAL, AppEntry.Reason.SIGNATURE_MISMATCH);
        assertPlan(app(), signedBy(), 35, AppEntry.Strategy.MANUAL, AppEntry.Reason.SIGNATURE_MISMATCH);
        AppEntry unknown = app();
        unknown.signers = Collections.emptyList();
        assertPlan(unknown, signedBy(), 35, AppEntry.Strategy.MANUAL, AppEntry.Reason.SIGNATURE_UNKNOWN);
    }

    @Test
    public void incompleteFiles() throws Exception {
        AppEntry app = app();
        app.splitCount = 2;
        assertPlan(app, null, 35, AppEntry.Strategy.MANUAL, AppEntry.Reason.SPLITS_INCOMPLETE);
        app.apkSizes = Arrays.asList(1L, 2L, 0L);
        assertPlan(app, null, 35, AppEntry.Strategy.MANUAL, AppEntry.Reason.APK_NOT_READABLE);
    }

    @Test
    public void oldTargetSdk() throws Exception {
        AppEntry app = app();
        app.targetSdk = 22;
        assertPlan(app, null, 33, AppEntry.Strategy.STAGED_APK, AppEntry.Reason.NONE);
        assertPlan(app, null, 34, AppEntry.Strategy.MANUAL, AppEntry.Reason.TARGET_SDK_TOO_OLD);
        app.targetSdk = 23;
        assertPlan(app, null, 34, AppEntry.Strategy.STAGED_APK, AppEntry.Reason.NONE);
        assertPlan(app, null, 35, AppEntry.Strategy.MANUAL, AppEntry.Reason.TARGET_SDK_TOO_OLD);
    }
}
