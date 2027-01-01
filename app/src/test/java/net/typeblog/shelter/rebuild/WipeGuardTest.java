package net.typeblog.shelter.rebuild;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

public class WipeGuardTest {
    private static final String OP = "operation";

    private FakeWorld mWorld;
    private FakeWorld.FakeProfile mProfile;

    @Before
    public void setUp() {
        mWorld = new FakeWorld();
        mProfile = mWorld.work;
    }

    private RebuildError remove() {
        return mProfile.guard.removeProfile(OP, mProfile.instanceId, (op, instance) -> true);
    }

    private void assertRefused(RebuildError expected) {
        assertEquals(expected, remove());
        assertTrue(mWorld.wipes.isEmpty());
    }

    @Test
    public void removesOnlyOnce() {
        mProfile.ignoreRemoval = true;
        assertEquals(RebuildError.NONE, remove());
        assertEquals(RebuildError.ALREADY_ATTEMPTED, remove());
        assertEquals(1, mWorld.wipes.size());
    }

    @Test
    public void untrustedCaller() {
        mProfile.callerTrusted = false;
        assertRefused(RebuildError.UNAUTHORIZED_CALLER);
    }

    @Test
    public void personalProfile() {
        // On the primary user, the same API would be a factory reset
        mProfile.systemUser = true;
        assertRefused(RebuildError.NOT_A_MANAGED_PROFILE);
        mProfile.systemUser = false;
        mProfile.managed = false;
        assertRefused(RebuildError.NOT_A_MANAGED_PROFILE);
    }

    @Test
    public void ownership() {
        mProfile.profileOwner = false;
        assertRefused(RebuildError.NOT_PROFILE_OWNER);
        mProfile.profileOwner = true;
        mProfile.deviceOwner = true;
        assertRefused(RebuildError.NOT_PROFILE_OWNER);
        mProfile.deviceOwner = false;
        mProfile.organizationOwned = true;
        assertRefused(RebuildError.ORGANIZATION_OWNED);
    }

    @Test
    public void missingPolicy() {
        mProfile.policyGranted = false;
        assertRefused(RebuildError.WIPE_POLICY_NOT_GRANTED);
    }

    @Test
    public void wrongInstance() {
        assertEquals(RebuildError.WRONG_PROFILE,
                mProfile.guard.removeProfile(OP, "other", (op, instance) -> true));
        assertTrue(mWorld.wipes.isEmpty());
    }

    @Test
    public void authorizerRefusesOrDies() {
        assertEquals(RebuildError.NOT_AUTHORIZED_BY_PERSONAL_PROFILE,
                mProfile.guard.removeProfile(OP, mProfile.instanceId, (op, instance) -> false));
        assertEquals(RebuildError.NOT_AUTHORIZED_BY_PERSONAL_PROFILE,
                mProfile.guard.removeProfile(OP, mProfile.instanceId, (op, instance) -> {
                    throw new Exception("dead");
                }));
        assertEquals(RebuildError.UNAUTHORIZED_CALLER,
                mProfile.guard.removeProfile(OP, mProfile.instanceId, null));
        assertTrue(mWorld.wipes.isEmpty());
    }

    @Test
    public void everythingIsCheckedAgainAfterAuthorization() {
        assertEquals(RebuildError.NOT_PROFILE_OWNER,
                mProfile.guard.removeProfile(OP, mProfile.instanceId, (op, instance) -> {
                    mProfile.profileOwner = false;
                    return true;
                }));
        assertTrue(mWorld.wipes.isEmpty());
    }

    @Test
    public void concurrentRequestIsRefused() {
        RebuildError[] inner = new RebuildError[1];
        mProfile.guard.removeProfile(OP, mProfile.instanceId, (op, instance) -> {
            inner[0] = mProfile.guard.removeProfile("another", mProfile.instanceId, (o, i) -> true);
            return true;
        });
        assertEquals(RebuildError.ALREADY_ATTEMPTED, inner[0]);
        assertEquals(1, mWorld.wipes.size());
    }

    @Test
    public void systemRefuses() {
        mProfile.wipeFailure = new SecurityException();
        assertEquals(RebuildError.REFUSED_BY_SYSTEM, remove());
    }
}
