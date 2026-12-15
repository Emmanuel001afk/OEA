package com.oea.launcher.pocket;

import android.content.Intent;
import android.os.Bundle;
import android.view.SurfaceControlViewHost.SurfacePackage;

/**
 * Guest -> Home notifications. Implementations only update atomic state or
 * post to Home's main Handler; they never call back into the guest synchronously.
 */
interface IPocketGuestCallback {
    void onAccepted(int pid);
    void onReady(in SurfacePackage surfacePackage);
    void onFirstFrame(String diagnostics);
    void onBackResult(long requestId, boolean handled);
    void onTextInputResult(long requestId, boolean active);
    void onHeartbeat(long nonce);
    void onExternalIntent(int navigationId, in Intent intent, in Bundle options, boolean forResult);
    void onRequestClose();
    void onRequestBackground();
    void onFailed(in Bundle failure);
    /** Last guest startup milestone; implementation performs a lock-free ordinal CAS. */
    oneway void onStartupStage(String stage);
    /** DOWN / slop-crossing MOVE / tap UP / CANCEL from the embedded ViewRoot. */
    oneway void onGuestTouch(int actionMasked);
}
