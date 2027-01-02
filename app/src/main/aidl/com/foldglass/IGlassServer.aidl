package com.foldglass;
import android.view.Surface;
interface IGlassServer {
    /** Display id of the connected glasses, or -1. */
    int externalDisplay();
    /** Display id of the built-in panel that is lit right now (cover screen when folded). */
    int internalDisplay();
    /** Creates the virtual screen, or re-targets it if it exists. Returns true if newly created. */
    boolean attach(in Surface surface, int width, int height, int dpi);
    void detachSurface();
    void setDpi(int dpi);
    void release();
    oneway void launchOnGlasses(String component);
    oneway void launchOnDisplay(String component, int displayId);
    oneway void touch(int action, float x, float y);
    oneway void scroll(float x, float y, float h, float v);
    oneway void key(int keyCode);
    /** Holds the TENT device state while the phone is being closed, so that closing does not sleep it. */
    oneway void holdTent(boolean hold);
    void linkClient(IBinder client);
    /** Path of the APK this helper was started from. Keep new methods last: an older helper may still be running. */
    String apk();
}
