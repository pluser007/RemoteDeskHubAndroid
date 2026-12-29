package com.freerdp.freerdpcore.presentation;

import android.content.Context;

/** Minimal compatibility stub: only referenced by LibFreeRDP.setConnectionInfo. */
public final class ApplicationSettingsActivity {
    private ApplicationSettingsActivity() {}

    public static String getClientName(Context context) { return "RemoteDeskHub"; }
    public static boolean getAutoReconnect(Context context) { return false; }
    public static boolean getAcceptAllCertificates(Context context) { return true; }
    public static boolean getSwapMouseButtons(Context context) { return false; }
    public static boolean getInvertScrolling(Context context) { return false; }
}
