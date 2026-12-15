package com.oea.launcher.pocket;

import android.content.Intent;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.IBinder;
import com.oea.launcher.pocket.IPocketGuestCallback;

/**
 * Home -> guest commands are exclusively one-way. A hung guest Looper must
 * never be able to turn a Back, resize, lifecycle or Close tap into a Home ANR.
 */
oneway interface IPocketGuestService {
    void open(
        String sessionId,
        String recordId,
        String sourcePackage,
        String sourceClass,
        String label,
        String customLabel,
        long createdAt,
        long lastOpenedAt,
        IBinder hostToken,
        int displayId,
        int width,
        int height,
        in Configuration configuration,
        IPocketGuestCallback callback
    );
    void relayout(String sessionId, int width, int height, in Configuration configuration);
    void rebindSurface(String sessionId, IBinder hostToken);
    void setHostState(String sessionId, int hostState);
    void requestBack(String sessionId, long requestId);
    /** Asks whether a real guest editor owns input; Home always bounds the reply. */
    void queryTextInput(String sessionId, long requestId);
    /** Clears a guest editor when an overlay focus lease ends. */
    void releaseTextInput(String sessionId);
    void heartbeat(String sessionId, long nonce);
    void deliverExternalResult(String sessionId, int navigationId, int resultCode, in Intent data);
    void deliverExternalFailure(String sessionId, int navigationId, String message);
    void setTouchReporting(String sessionId, boolean enabled);
    void close(String sessionId);
}
