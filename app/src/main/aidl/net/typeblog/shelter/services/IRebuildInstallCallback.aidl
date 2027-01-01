// IRebuildInstallCallback.aidl
package net.typeblog.shelter.services;

import android.app.PendingIntent;

interface IRebuildInstallCallback {
    void onUserActionRequired(in PendingIntent confirmation);
    void onFinished(boolean success, String message, long copyMillis, long systemMillis);
}
