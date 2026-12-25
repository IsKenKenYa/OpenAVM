package android.system.virtualmachine;

public interface VirtualMachineCallback {
    int STOP_REASON_VIRTUALIZATION_SERVICE_DIED = 1;
    int STOP_REASON_INFRASTRUCTURE_ERROR = 2;
    int STOP_REASON_KILLED = 3;
    int STOP_REASON_UNKNOWN = 4;
    int STOP_REASON_SHUTDOWN = 5;
    int STOP_REASON_START_FAILED = 6;
    int STOP_REASON_REBOOT = 7;
    int STOP_REASON_CRASH = 8;

    void onPayloadStarted(VirtualMachine vm);
    void onPayloadReady(VirtualMachine vm);
    void onPayloadFinished(VirtualMachine vm, int exitCode);
    void onError(VirtualMachine vm, int errorCode, String message);
    void onStopped(VirtualMachine vm, int reason);
}
