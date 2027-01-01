package net.typeblog.shelter.rebuild;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.UUID;

public class RebuildStateStoreTest {
    @Rule
    public TemporaryFolder mFolder = new TemporaryFolder();

    private RebuildStateStore mStore;
    private RebuildOperation mOp;

    @Before
    public void setUp() throws Exception {
        mStore = new RebuildStateStore(mFolder.getRoot());
        mOp = new RebuildOperation();
        mOp.id = UUID.randomUUID().toString();
        mOp.state = RebuildState.SCANNING;
        mOp.apps.add(new FakeWorld().addApp("a.b", 2, false).entry);
        mOp.addTiming("scan", 5);
    }

    private void damage(String name) throws IOException {
        try (FileOutputStream os = new FileOutputStream(new File(mFolder.getRoot(), name), true)) {
            os.write('x');
        }
    }

    @Test
    public void roundTrip() throws Exception {
        assertNull(mStore.load());
        mStore.save(mOp);
        assertEquals(mOp.toJson().toString(), mStore.load().toJson().toString());
        mStore.clear();
        assertNull(mStore.load());
    }

    @Test
    public void damagedFileFallsBackToOlderGeneration() throws Exception {
        mStore.save(mOp);
        mOp.state = RebuildState.PREPARING_SNAPSHOT;
        mStore.save(mOp);
        damage("operation.json");
        assertEquals(RebuildState.SCANNING, mStore.load().state);
        damage("operation.json.bak");
        try {
            mStore.load();
            fail();
        } catch (IOException e) {
            // Must not be mistaken for "there is none"
        }
    }

    @Test
    public void crashWhileReplacing() throws Exception {
        mStore.save(mOp);
        mOp.state = RebuildState.PREPARING_SNAPSHOT;
        mStore.save(mOp);
        assertTrue(new File(mFolder.getRoot(), "operation.json").delete());
        assertEquals(RebuildState.SCANNING, mStore.load().state);
    }

    @Test
    public void invalidContentIsRejected() throws Exception {
        for (String name : new String[]{"../../evil", "a/b", "", "a..b"}) {
            JSONObject json = mOp.apps.get(0).toJson().put("package", name);
            try {
                AppEntry.fromJson(json);
                fail(name);
            } catch (JSONException e) {
                // expected
            }
        }
        for (JSONObject json : new JSONObject[]{
                mOp.toJson().put("id", "../x"), mOp.toJson().put("version", 99), mOp.toJson().put("state", "?")}) {
            try {
                RebuildOperation.fromJson(json);
                fail();
            } catch (JSONException e) {
                // expected
            }
        }
    }

    @Test
    public void snapshotContainsNoSecrets() throws Exception {
        assertFalse(mOp.toJson().toString().contains("auth_key"));
    }

    @Test
    public void removalIsOnlyReachableFromConfirmation() {
        for (RebuildState state : RebuildState.values()) {
            assertEquals(state == RebuildState.AWAITING_CONFIRMATION || state == RebuildState.REMOVAL_REQUESTED,
                    state.canTransitionTo(RebuildState.REMOVAL_REQUESTED));
            // Nothing after the request can lead back to a confirmation
            if (!state.isBeforeRemoval()) {
                assertFalse(state.canTransitionTo(RebuildState.AWAITING_CONFIRMATION));
                assertFalse(state != RebuildState.IDLE && state.canTransitionTo(RebuildState.SCANNING));
            }
        }
    }
}
