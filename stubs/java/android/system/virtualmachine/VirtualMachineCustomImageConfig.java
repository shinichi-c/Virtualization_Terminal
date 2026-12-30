package android.system.virtualmachine;

import android.os.ParcelFileDescriptor;

public class VirtualMachineCustomImageConfig {
    private DisplayConfig displayConfig = new DisplayConfig.Builder().build();
    private boolean useTouch = true;
    private boolean useKeyboard = true;
    private boolean useMouse = true;
    private boolean useTrackpad = true;
    private boolean useSwitches = false;

    public DisplayConfig getDisplayConfig() { return displayConfig; }
    public boolean useTouch() { return useTouch; }
    public boolean useKeyboard() { return useKeyboard; }
    public boolean useMouse() { return useMouse; }
    public boolean useTrackpad() { return useTrackpad; }
    public boolean useSwitches() { return useSwitches; }

    public static class SharedPath {
        public SharedPath(String a, int b, int c, int d, int e, int f, String g, String h, String i) {}
    }
    public static class AudioConfig {
        public static class Builder {
            public Builder setUseMicrophone(boolean b) { return this; }
            public Builder setUseSpeaker(boolean b) { return this; }
            public AudioConfig build() { return new AudioConfig(); }
        }
    }
    public static class Partition {
        public Partition(String label, String path, boolean writable, String guid) {}
    }
    public static class Disk {
        public static Disk RWDisk(String image) { return new Disk(); }
        public static Disk RODisk(String image) { return new Disk(); }
        public void addPartition(Partition p) {}
    }
    public static class DisplayConfig {
        public int width = 1280;
        public int height = 720;
        public int horizontalDpi = 160;
        public int verticalDpi = 160;
        public int refreshRate = 60;
        public static class Builder {
            private final DisplayConfig c = new DisplayConfig();
            public Builder setWidth(int w) { c.width = w; return this; }
            public Builder setHeight(int h) { c.height = h; return this; }
            public Builder setHorizontalDpi(int d) { c.horizontalDpi = d; return this; }
            public Builder setVerticalDpi(int d) { c.verticalDpi = d; return this; }
            public Builder setRefreshRate(int r) { c.refreshRate = r; return this; }
            public DisplayConfig build() { return c; }
        }
    }
    public static class GpuConfig {
        public static class Builder {
            public Builder setPciAddress(String s) { return this; }
            public Builder setRendererFeatures(String s) { return this; }
            public Builder setRendererUseEgl(boolean b) { return this; }
            public Builder setContextTypes(String[] s) { return this; }
            public Builder setWaylandSocketFd(ParcelFileDescriptor fd) { return this; }
            public GpuConfig build() { return new GpuConfig(); }
        }
    }
    public static class SmbiosOptions {
        public SmbiosOptions(String a, String b, String c, String d, String e, String f, String[] g) {}
    }
    public static class UsbConfig {
        public static class Builder {
            public Builder setController(boolean b) { return this; }
            public Builder setDevices(String[] d) { return this; }
            public UsbConfig build() { return new UsbConfig(); }
        }
    }
    public static class Builder {
        private final VirtualMachineCustomImageConfig cfg = new VirtualMachineCustomImageConfig();
        public Builder setName(String s) { return this; }
        public Builder setOsName(String s) { return this; }
        public Builder setBootloaderPath(String s) { return this; }
        public Builder setKernelPath(String s) { return this; }
        public Builder setInitrdPath(String s) { return this; }
        public Builder setPflashPaths(String[] s) { return this; }
        public Builder useNetwork(boolean b) { return this; }
        public Builder useAutoMemoryBalloon(boolean b) { return this; }
        public Builder useTouch(boolean b) { cfg.useTouch = b; return this; }
        public Builder useKeyboard(boolean b) { cfg.useKeyboard = b; return this; }
        public Builder useMouse(boolean b) { cfg.useMouse = b; return this; }
        public Builder useTrackpad(boolean b) { cfg.useTrackpad = b; return this; }
        public Builder useSwitches(boolean b) { cfg.useSwitches = b; return this; }
        public Builder setAudioConfig(AudioConfig a) { return this; }
        public Builder setDisplayConfig(DisplayConfig d) { if (d != null) cfg.displayConfig = d; return this; }
        public Builder setGpuConfig(GpuConfig g) { return this; }
        public Builder setUsbConfig(UsbConfig u) { return this; }
        public Builder addParam(String p) { return this; }
        public Builder addDisk(Disk d) { return this; }
        public Builder addSharedPath(SharedPath p) { return this; }
        public Builder setSmbiosOptions(SmbiosOptions o) { return this; }
        public VirtualMachineCustomImageConfig build() { return cfg; }
    }
}
