// IRebuildIdentityCallback.aidl
package net.typeblog.shelter.services;

import android.os.Bundle;

// Delivered through a callback so that the receiver can see who is really on the other side
interface IRebuildIdentityCallback {
    void onIdentity(in Bundle identity);
}
