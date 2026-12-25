package android.system.virtualmachine;

import java.io.File;

/**
 * AOSP packages/modules/Virtualization @SystemApi / @Hide compileOnly 桩定义。
 * 仅参与编译期类型校验，运行时由设备 com.android.virt APEX 提供真实实现。
 */
public final class VirtualMachineCustomImageConfig {
    private VirtualMachineCustomImageConfig() {}

    public static final class Disk {
        public static Disk RWDisk(String imagePath) {
            throw new RuntimeException("Stub!");
        }

        public static Disk RODisk(String imagePath) {
            throw new RuntimeException("Stub!");
        }
    }

    public static final class Builder {
        public Builder() {}

        public Builder setName(String name) {
            throw new RuntimeException("Stub!");
        }

        public Builder setKernelPath(String kernelPath) {
            throw new RuntimeException("Stub!");
        }

        public Builder setInitrdPath(String initrdPath) {
            throw new RuntimeException("Stub!");
        }

        public Builder addDisk(Disk disk) {
            throw new RuntimeException("Stub!");
        }

        public Builder addParam(String param) {
            throw new RuntimeException("Stub!");
        }

        public VirtualMachineCustomImageConfig build() {
            throw new RuntimeException("Stub!");
        }
    }
}
