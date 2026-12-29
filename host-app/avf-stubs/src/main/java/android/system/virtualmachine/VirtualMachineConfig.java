package android.system.virtualmachine;

import android.content.Context;
import java.io.File;

/**
 * AOSP @SystemApi VirtualMachineConfig compileOnly 桩定义。
 * 仅暴露安全的 CPU_TOPOLOGY_ONE_CPU 与 CPU_TOPOLOGY_MATCH_HOST，严禁触碰 Android 17 封锁的内部 CpuOptions。
 */
public final class VirtualMachineConfig {
    public static final int CPU_TOPOLOGY_ONE_CPU = 0;
    public static final int CPU_TOPOLOGY_MATCH_HOST = 1;
    public static final int DEBUG_LEVEL_NONE = 0;
    public static final int DEBUG_LEVEL_FULL = 1;

    private VirtualMachineConfig() {}

    public static final class Builder {
        public Builder(Context context) {
            throw new RuntimeException("Stub!");
        }

        public Builder setProtectedVm(boolean protectedVm) {
            throw new RuntimeException("Stub!");
        }

        public Builder setPayloadBinaryName(String payloadBinaryName) {
            throw new RuntimeException("Stub!");
        }

        public Builder setMemoryBytes(long memoryBytes) {
            throw new RuntimeException("Stub!");
        }

        public Builder setCpuTopology(int cpuTopology) {
            throw new RuntimeException("Stub!");
        }

        public Builder setDebugLevel(int debugLevel) {
            throw new RuntimeException("Stub!");
        }

        public Builder setCustomImageConfig(VirtualMachineCustomImageConfig customImageConfig) {
            throw new RuntimeException("Stub!");
        }

        public VirtualMachineConfig build() {
            throw new RuntimeException("Stub!");
        }
    }
}
