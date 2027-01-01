package net.typeblog.shelter.rebuild;

// Everything that can go wrong and that the user has to be told about. These names are
// persisted and sent between profiles; the UI maps them to localized strings.
public enum RebuildError {
    NONE,
    // Preparation
    WORK_PROFILE_UNAVAILABLE,
    NOT_A_SHELTER_PROFILE,
    INSUFFICIENT_STORAGE,
    STAGING_FAILED,
    STATE_NOT_SAVED,
    ALREADY_RUNNING,
    // Confirmation
    NOT_CONFIRMABLE,
    DRY_RUN,
    PARTIAL_RESTORE_NOT_ACCEPTED,
    SNAPSHOT_OUTDATED,
    SNAPSHOT_DAMAGED,
    // Refusals of the work profile; the profile was definitely NOT removed by us
    UNAUTHORIZED_CALLER,
    NOT_PROFILE_OWNER,
    NOT_A_MANAGED_PROFILE,
    ORGANIZATION_OWNED,
    WRONG_PROFILE,
    ALREADY_ATTEMPTED,
    NOT_AUTHORIZED_BY_PERSONAL_PROFILE,
    WIPE_POLICY_NOT_GRANTED,
    REFUSED_BY_SYSTEM,
    // After we asked for removal
    REMOVAL_NOT_OBSERVED,
    PROVISIONING_NOT_ALLOWED,
    PROVISIONING_CANCELLED,
    PROFILE_NOT_READY;

    public static RebuildError parse(String name) {
        for (RebuildError e : values()) {
            if (e.name().equals(name)) return e;
        }
        return NONE;
    }
}
