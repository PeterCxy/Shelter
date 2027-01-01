// IRebuildService.aidl
package net.typeblog.shelter.services;

import android.app.PendingIntent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;

import net.typeblog.shelter.services.IRebuildAuthorizer;
import net.typeblog.shelter.services.IRebuildIdentityCallback;
import net.typeblog.shelter.services.IRebuildInstallCallback;
import net.typeblog.shelter.services.IRebuildResetCallback;

// Provided by Shelter in the work profile, for Shelter in the personal profile only.
interface IRebuildService {
    void identify(IRebuildIdentityCallback callback);
    ParcelFileDescriptor scan();
    ParcelFileDescriptor openApk(String packageName, int index);
    Bitmap loadIcon(String packageName, int size);
    // Returns the name of a RebuildError
    String removeProfile(String operationId, String instanceId, IRebuildAuthorizer authorizer);
    Bundle query(String packageName);
    // null if Shelter is allowed to ask for installations already
    PendingIntent getInstallPermissionRequest();
    void install(String packageName, in ParcelFileDescriptor[] apks, in long[] sizes, IRebuildInstallCallback callback);
    void abandonInstall(String packageName);
    boolean installExisting(String packageName);
    boolean enableSystemApp(String packageName);
    boolean setFrozen(String packageName, boolean frozen);
    void applySettings(String json);
    void clearAppData(String packageName, IRebuildResetCallback callback);
}
