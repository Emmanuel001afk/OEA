package org.oeatest.nativefixture;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;

/** Test-only service proves JNI in the real installed app process. */
public final class BaselineService extends Service {
    @Override public IBinder onBind(Intent intent) {
        return new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                if (code != 1 || reply == null) return false;
                try {
                    NativeProbe.load();
                    reply.writeNoException();
                    reply.writeInt(NativeProbe.conventional());
                    reply.writeInt(NativeProbe.registered());
                } catch (Throwable error) {
                    reply.writeException(new IllegalStateException("Fixture JNI failed", error));
                }
                return true;
            }
        };
    }
}
