// IRebuildResetCallback.aidl
package net.typeblog.shelter.services;

interface IRebuildResetCallback {
    // The name of an AppResetRunner.Result
    void onFinished(String result);
}
