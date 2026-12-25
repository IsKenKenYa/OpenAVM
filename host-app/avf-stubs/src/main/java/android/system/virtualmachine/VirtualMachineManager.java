package android.system.virtualmachine;

public final class VirtualMachineManager {
    public static final int CAPABILITY_PROTECTED_VM = 1 << 0;
    public static final int CAPABILITY_NON_PROTECTED_VM = 1 << 1;

    private VirtualMachineManager() {}

    public int getCapabilities() {
        throw new RuntimeException("Stub!");
    }

    public VirtualMachine create(String name, VirtualMachineConfig config)
            throws VirtualMachineException {
        throw new RuntimeException("Stub!");
    }

    public VirtualMachine get(String name) throws VirtualMachineException {
        throw new RuntimeException("Stub!");
    }

    public VirtualMachine getOrCreate(String name, VirtualMachineConfig config)
            throws VirtualMachineException {
        throw new RuntimeException("Stub!");
    }

    public void delete(String name) throws VirtualMachineException {
        throw new RuntimeException("Stub!");
    }
}
