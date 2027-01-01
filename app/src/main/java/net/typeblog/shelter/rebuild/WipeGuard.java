package net.typeblog.shelter.rebuild;

// The one and only path in Shelter that ends up removing a profile. Runs INSIDE the work profile.
// Every single check has to pass, and anything unexpected counts as a failed check. A refusal is
// a guarantee that the removal API has not been called successfully.
public class WipeGuard {
    // The world as seen from inside the (supposed) work profile
    public interface Environment {
        // The calling process is Shelter itself, running as another user of the same profile group
        boolean isCallerShelterInOtherProfile();
        // We are not running as the primary user of the device
        boolean isSystemUser();
        boolean isManagedProfile();
        boolean isProfileOwner();
        boolean isDeviceOwner();
        boolean isOrganizationOwned();
        boolean isWipePolicyGranted();
        String getInstanceId();
        // ID of the last operation for which a removal was attempted in this profile, or null
        String getAttemptedOperation();
        // Must be written to disk when this returns true
        boolean setAttemptedOperation(String operationId);
        // Removes the current profile, and nothing else
        void removeCurrentProfile();
    }

    // Asks the personal profile, right before doing it, if this is really what it wants NOW.
    // This is what makes delayed or replayed requests useless.
    public interface Authorizer {
        boolean authorize(String operationId, String instanceId) throws Exception;
    }

    private final Environment mEnv;
    private boolean mInProgress = false;

    public WipeGuard(Environment env) {
        mEnv = env;
    }

    // NONE means that the system accepted the removal
    public RebuildError removeProfile(String operationId, String instanceId, Authorizer authorizer) {
        // The caller's identity is only valid on the thread of the incoming call: check it first
        if (!safely(mEnv::isCallerShelterInOtherProfile)) return RebuildError.UNAUTHORIZED_CALLER;

        synchronized (this) {
            if (mInProgress) return RebuildError.ALREADY_ATTEMPTED;
            mInProgress = true;
        }
        try {
            return removeProfileLocked(operationId, instanceId, authorizer);
        } catch (RuntimeException e) {
            return RebuildError.REFUSED_BY_SYSTEM;
        } finally {
            synchronized (this) {
                mInProgress = false;
            }
        }
    }

    private RebuildError removeProfileLocked(String operationId, String instanceId, Authorizer authorizer) {
        if (operationId == null || instanceId == null || authorizer == null) {
            return RebuildError.UNAUTHORIZED_CALLER;
        }
        RebuildError error = checkProfile();
        if (error != RebuildError.NONE) return error;
        if (!instanceId.equals(mEnv.getInstanceId())) return RebuildError.WRONG_PROFILE;
        if (operationId.equals(mEnv.getAttemptedOperation())) return RebuildError.ALREADY_ATTEMPTED;
        if (!safely(() -> authorizer.authorize(operationId, instanceId))) {
            return RebuildError.NOT_AUTHORIZED_BY_PERSONAL_PROFILE;
        }
        // From here on this operation has used up its only chance, whatever happens
        if (!mEnv.setAttemptedOperation(operationId)) return RebuildError.STATE_NOT_SAVED;

        // Time has passed while we were waiting for the other side
        error = checkProfile();
        if (error != RebuildError.NONE) return error;
        mEnv.removeCurrentProfile();
        return RebuildError.NONE;
    }

    // Calling the same API from the owner of a primary user would be a factory reset
    private RebuildError checkProfile() {
        if (mEnv.isSystemUser() || !mEnv.isManagedProfile()) return RebuildError.NOT_A_MANAGED_PROFILE;
        if (!mEnv.isProfileOwner() || mEnv.isDeviceOwner()) return RebuildError.NOT_PROFILE_OWNER;
        if (mEnv.isOrganizationOwned()) return RebuildError.ORGANIZATION_OWNED;
        if (!mEnv.isWipePolicyGranted()) return RebuildError.WIPE_POLICY_NOT_GRANTED;
        return RebuildError.NONE;
    }

    private interface Check {
        boolean run() throws Exception;
    }

    private static boolean safely(Check check) {
        try {
            return check.run();
        } catch (Exception e) {
            return false;
        }
    }
}
