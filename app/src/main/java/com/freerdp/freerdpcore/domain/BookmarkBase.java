package com.freerdp.freerdpcore.domain;

/**
 * Minimal compatibility stub: only referenced by LibFreeRDP.setConnectionInfo,
 * which RemoteDeskHub replaces with LibFreeRDP.parseArguments.
 */
public class BookmarkBase {
    public static final int TYPE_MANUAL = 0;

    public int getType() { return TYPE_MANUAL; }
    public int getPort() { return 3389; }
    public String getHostname() { return ""; }
    public String getUsername() { return ""; }
    public String getDomain() { return ""; }
    public String getPassword() { return ""; }
    public boolean getEnableGatewaySettings() { return false; }

    public ScreenSettings getActiveScreenSettings() { return new ScreenSettings(); }
    public AdvancedSettings getAdvancedSettings() { return new AdvancedSettings(); }
    public DebugSettings getDebugSettings() { return new DebugSettings(); }
    public PerformanceFlags getActivePerformanceFlags() { return new PerformanceFlags(); }
    public GatewaySettings getGatewaySettings() { return new GatewaySettings(); }

    public static class ScreenSettings {
        public int getWidth() { return 1280; }
        public int getHeight() { return 800; }
        public int getColors() { return 32; }
        public boolean isCustomScale() { return false; }
        public int getScaleDesktop() { return 100; }
        public int getScaleDevice() { return 100; }
        public int getScalePreset() { return 100; }
    }

    public static class AdvancedSettings {
        public int getTlsSecLevel() { return -1; }
        public int getTlsMinLevel() { return -1; }
        public boolean getConsoleMode() { return false; }
        public boolean getVmConnectMode() { return false; }
        public String getVmConnectGuid() { return ""; }
        public int getSecurity() { return 0; }
        public String getRemoteProgram() { return ""; }
        public String getWorkDir() { return ""; }
        public String getAlternateShell() { return ""; }
        public boolean getRedirectSDCard() { return false; }
        public String getLoadBalanceInfo() { return ""; }
        public boolean getRedirectClipboard() { return true; }
        public boolean getRedirectPrinter() { return false; }
        public int getRedirectSound() { return 1; }
        public boolean getRedirectMicrophone() { return false; }
        public boolean getRedirectCamera() { return false; }
    }

    public static class DebugSettings {
        public boolean getAsyncChannel() { return false; }
        public boolean getAsyncUpdate() { return false; }
        public int getDebugLevel() { return 0; }
    }

    public static class PerformanceFlags {
        public boolean getRemoteFX() { return false; }
        public boolean getGfx() { return false; }
        public boolean getH264() { return false; }
        public boolean getWallpaper() { return true; }
        public boolean getFullWindowDrag() { return true; }
        public boolean getMenuAnimations() { return true; }
        public boolean getTheming() { return true; }
        public boolean getFontSmoothing() { return true; }
        public boolean getDesktopComposition() { return true; }
    }

    public static class GatewaySettings {
        public String getHostname() { return ""; }
        public int getPort() { return 443; }
        public String getUsername() { return ""; }
        public String getDomain() { return ""; }
        public String getPassword() { return ""; }
    }
}
