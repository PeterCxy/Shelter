package net.typeblog.shelter.rebuild;

import java.util.EnumSet;
import java.util.Set;

// States of a full work profile rebuild. The state is always persisted in the personal
// profile BEFORE the corresponding action is executed, so that whatever we read back after
// a crash is never "behind" what might already have happened.
public enum RebuildState {
    IDLE,
    // --- The old profile is untouched in all of these ---
    SCANNING,
    PREPARING_SNAPSHOT,
    STAGING_APPLICATIONS,
    VERIFYING_SNAPSHOT,
    AWAITING_CONFIRMATION,
    // --- We asked for removal, the old profile may or may not be there any more ---
    REMOVAL_REQUESTED,
    WAITING_FOR_REMOVAL,
    // --- The old profile is known to be gone ---
    PROFILE_REMOVED,
    AWAITING_PROVISIONING,
    PROVISIONING,
    WAITING_FOR_PROFILE_READY,
    RESTORING_APPLICATIONS,
    RESTORING_SETTINGS,
    VERIFYING_RESTORE,
    // --- Terminal, or waiting for the user to make a decision ---
    COMPLETED,
    PARTIALLY_COMPLETED,
    CANCELLED,
    FAILED,
    RECOVERY_REQUIRED;

    private static final Set<RebuildState> BEFORE_REMOVAL = EnumSet.range(SCANNING, AWAITING_CONFIRMATION);
    private static final Set<RebuildState> REMOVAL_PENDING = EnumSet.of(REMOVAL_REQUESTED, WAITING_FOR_REMOVAL);
    private static final Set<RebuildState> AFTER_REMOVAL = EnumSet.range(PROFILE_REMOVED, VERIFYING_RESTORE);
    private static final Set<RebuildState> RESTORING = EnumSet.range(RESTORING_APPLICATIONS, VERIFYING_RESTORE);

    public boolean isBeforeRemoval() {
        return BEFORE_REMOVAL.contains(this);
    }

    public boolean isRemovalPending() {
        return REMOVAL_PENDING.contains(this);
    }

    public boolean isAfterRemoval() {
        return AFTER_REMOVAL.contains(this);
    }

    public boolean isRestoring() {
        return RESTORING.contains(this);
    }

    // Nothing is left to be done and no recovery files are needed
    public boolean isFinished() {
        return this == IDLE || this == COMPLETED || this == CANCELLED || this == FAILED;
    }

    public boolean canTransitionTo(RebuildState next) {
        if (next == this) return true;
        switch (next) {
            case IDLE:
                return false;
            case SCANNING:
                // Only an interrupted preparation may start over within the same operation
                return this == IDLE || isBeforeRemoval();
            case PREPARING_SNAPSHOT:
                return this == SCANNING;
            case STAGING_APPLICATIONS:
                return this == PREPARING_SNAPSHOT;
            case VERIFYING_SNAPSHOT:
                return this == STAGING_APPLICATIONS;
            case AWAITING_CONFIRMATION:
                return this == VERIFYING_SNAPSHOT;
            case REMOVAL_REQUESTED:
                // The ONLY way to get to the destructive step. In particular there is no way
                // back here from any later state: one operation can ask for removal only once.
                return this == AWAITING_CONFIRMATION;
            case WAITING_FOR_REMOVAL:
                return this == REMOVAL_REQUESTED;
            case PROFILE_REMOVED:
                // The user is always free to remove the profile by themselves in Settings
                return this == AWAITING_CONFIRMATION || isRemovalPending() || this == RECOVERY_REQUIRED;
            case AWAITING_PROVISIONING:
                // Any later state can fall back here if the new profile disappears again
                return isAfterRemoval() || this == PARTIALLY_COMPLETED;
            case PROVISIONING:
                return this == AWAITING_PROVISIONING;
            case WAITING_FOR_PROFILE_READY:
                // Verified again each time before anything is restored
                return this == AWAITING_PROVISIONING || this == PROVISIONING || isRestoring()
                        || this == PARTIALLY_COMPLETED;
            case RESTORING_APPLICATIONS:
                return this == WAITING_FOR_PROFILE_READY;
            case RESTORING_SETTINGS:
                return this == RESTORING_APPLICATIONS;
            case VERIFYING_RESTORE:
                return this == RESTORING_SETTINGS;
            case COMPLETED:
            case PARTIALLY_COMPLETED:
                return this == VERIFYING_RESTORE;
            case CANCELLED:
                // Explicitly discarding an operation is always possible
                return !isFinished();
            case FAILED:
                return isBeforeRemoval();
            case RECOVERY_REQUIRED:
                return isRemovalPending();
            default:
                return false;
        }
    }
}
