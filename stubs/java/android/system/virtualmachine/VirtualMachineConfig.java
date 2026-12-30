package android.system.virtualmachine;

import android.content.Context;

public class VirtualMachineConfig {
    public static final int CPU_TOPOLOGY_ONE_CPU = 0;
    public static final int CPU_TOPOLOGY_MATCH_HOST = 1;
    public static final int DEBUG_LEVEL_NONE = 0;
    public static final int DEBUG_LEVEL_FULL = 1;

    private int debugLevel = DEBUG_LEVEL_FULL;
    private VirtualMachineCustomImageConfig customImageConfig = new VirtualMachineCustomImageConfig();

    public int getDebugLevel() { return debugLevel; }
    public VirtualMachineCustomImageConfig getCustomImageConfig() { return customImageConfig; }

    public static class Builder {
        private final VirtualMachineConfig cfg = new VirtualMachineConfig();
        public Builder(Context ctx) {}
        public Builder setProtectedVm(boolean b) { return this; }
        public Builder setMemoryBytes(long b) { return this; }
        public Builder setShouldUseHugepages(boolean b) { return this; }
        public Builder setConsoleInputDevice(String s) { return this; }
        public Builder setCpuTopology(int t) { return this; }
        public Builder setCustomImageConfig(VirtualMachineCustomImageConfig c) {
            if (c != null) cfg.customImageConfig = c;
            return this;
        }
        public Builder setDebugLevel(int l) { cfg.debugLevel = l; return this; }
        public Builder setVmOutputCaptured(boolean b) { return this; }
        public Builder setConnectVmConsole(boolean b) { return this; }
        public Builder setVmConsoleInputSupported(boolean b) { return this; }
        public VirtualMachineConfig build() { return cfg; }
    }
}
