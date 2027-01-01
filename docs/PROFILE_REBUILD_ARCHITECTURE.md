# Profile rebuild: architecture

The same APK runs in both profiles. The personal side keeps all state and makes all decisions, because it is the only side that survives. The work side only carries out single requests.

```
Personal profile                                 Work profile
RebuildActivity / AppSelectActivity
        |
RebuildCoordinator (threads, connection)
        |
RebuildEngine (state machine, no Android APIs)
   |          |            |
   |   RebuildStateStore   ApkStagingManager
   |   RestorePlanner
RemoteWorkProfile  ------ Binder -------------->  RebuildServiceImpl
                                                     |-- WipeGuard
                                                     `-- SessionInstaller
```

`RebuildEngine` only knows the interfaces `WorkProfile` and `RebuildPlatform`. Unit tests replace both with `FakeWorld`.

## States

`SCANNING → PREPARING_SNAPSHOT → STAGING_APPLICATIONS → VERIFYING_SNAPSHOT → AWAITING_CONFIRMATION → REMOVAL_REQUESTED → WAITING_FOR_REMOVAL → PROFILE_REMOVED → AWAITING_PROVISIONING → PROVISIONING → WAITING_FOR_PROFILE_READY → RESTORING_APPLICATIONS → RESTORING_SETTINGS → VERIFYING_RESTORE → COMPLETED`

Other outcomes are `PARTIALLY_COMPLETED`, `CANCELLED`, `FAILED` and `RECOVERY_REQUIRED`.

- A state is written to disk **before** the action it stands for. If it can't be saved, the action does not happen.
- `REMOVAL_REQUESTED` can only be reached from `AWAITING_CONFIRMATION`, and only from the button in the dialog.
- `reconcile()` compares the saved state with the profiles that exist. It never starts anything destructive.
- `RESULT_OK` from Android's provisioning is only a hint. The new profile has to answer with a different serial number and instance ID, and as an unlocked managed profile owned by Shelter.

## Safety of the removal

`DevicePolicyManager.wipeData(0)` is called in exactly one place, `RebuildServiceImpl.WipeEnvironment`, and only through `WipeGuard`. All of these must hold; any exception counts as a "no":

1. The Binder caller is Shelter's own app ID, running as another user of the same profile group. The kernel provides this information.
2. The current user is not the system user, and is a managed profile. Calling the same API as the owner of a primary user would be a factory reset.
3. Shelter is the profile owner, not the device owner, and the device is not organization-owned.
4. The wipe policy has been granted.
5. The request names the random instance ID of this very profile.
6. This operation has not attempted a removal here before.
7. The personal side, asked through a callback at that moment, confirms. This authorization works once, and only while the confirmation is being processed.

The attempt is then recorded synchronously and 2–4 are checked again. Profiles are identified by serial number, since Android reuses user IDs (this was observed during testing).

No exported component was added. The new activities are not exported.

## Storage

Everything is in `getNoBackupFilesDir()/rebuild/` of the personal profile:

| Path | Content |
|---|---|
| `operation.json`, `.bak` | Current operation, with a SHA-256 checksum. Replaced atomically |
| `history.json` | Outcome and counters of the last 20 rebuilds, without app names |
| `staging/<operation>/<hash>/<n>.apk` | Temporary APKs |

No part of a path comes from the work profile. Copies are checked for size, SHA-256, a complete archive, and identity, version and signature of the package. They are checked again right before the deletion.

Keeping the APKs as a permanent template was considered and rejected. Copying took 0.3–0.5 s for 29 MB in testing, while a template would occupy that space permanently and become outdated. Copies that are still valid are reused within one operation.

## Installation

The work side writes a `PackageInstaller` session. When Android wants a confirmation, the work side wraps the intent in a `PendingIntent` and sends it over Binder, so that the visible `RebuildActivity` can launch it. A new profile does not allow Shelter to install anything yet, and Android aborts the first session while asking for that. Shelter therefore opens the permission page first.

## Changes to existing behavior

- `device_admin.xml` requests `wipe-data`. Android re-reads this at boot for existing installations.
- `AuthenticationUtility` sends a new key until the other side has proven that it arrived. Previously, a lost first intent locked the two sides out of each other.
- `MainActivity` no longer stops its services when it is only being recreated. It used to lose the connection and show an empty list, e.g. after switching to the dark theme.
- `MainActivity` ignores a click on Settings while it is still connecting, which used to crash.
