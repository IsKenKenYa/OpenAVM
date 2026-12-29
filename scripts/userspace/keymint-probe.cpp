// SPDX-License-Identifier: AGPL-3.0-only
// Debug Guest only. The pinned platform libraries use libc++ ABI v1, not
// the separately namespaced NDK runtime. Never link this into the host APK.
#include <__config_site>
#if _LIBCPP_ABI_VERSION != 1
#error Incompatible platform libc++ ABI
#endif
#undef _LIBCPP_ABI_NAMESPACE
#define _LIBCPP_ABI_NAMESPACE __1
#include <memory>
#include <android/binder_ibinder.h>
#include <android/binder_parcel.h>
#include <sys/system_properties.h>
#include <sys/auxv.h>
#include <unistd.h>
#include <cstdio>
#include <cstring>

namespace aidl::android::hardware::security::keymint {
enum class SecurityLevel : int32_t { SOFTWARE = 0 };
class IKeyMintDevice;
std::shared_ptr<IKeyMintDevice> CreateKeyMintDevice(SecurityLevel);
}
namespace km = aidl::android::hardware::security::keymint;

// Platform-only NDK entry points exported by this exact Guest libbinder_ndk.
// The host application never calls them. Use the generated AIDL marshaller
// rather than duplicating the C++ interface or relying on vtable offsets.
extern "C" binder_exception_t AServiceManager_addService(AIBinder*, const char*);
extern "C" bool ABinderProcess_setThreadPoolMaxThreadCount(uint32_t);
extern "C" void ABinderProcess_joinThreadPool();
extern binder_status_t writeDevice(AParcel*, const std::shared_ptr<km::IKeyMintDevice>&)
    __asm__("_ZN4aidl7android8hardware8security7keymint14IKeyMintDevice13writeToParcelEP7AParcelRKNSt3__110shared_ptrIS4_EE");

static int fail(const char* step, binder_status_t status = STATUS_UNKNOWN_ERROR) {
    std::fprintf(stderr, "KeyMint probe failed step=%s status=%d\n", step, status);
    return 1;
}

// Stable AIDL reserves LAST_CALL_TRANSACTION for getInterfaceVersion.
// Check the running implementation, not the version suffix of its DSO.
static int32_t interfaceVersion(AIBinder* binder) {
    AParcel* in = nullptr;
    if (AIBinder_prepareTransaction(binder, &in) != STATUS_OK) return -1;
    AParcel* out = nullptr;
    const auto result = AIBinder_transact(binder, LAST_CALL_TRANSACTION, &in, &out, 0);
    std::unique_ptr<AParcel, decltype(&AParcel_delete)> reply(out, AParcel_delete);
    if (result != STATUS_OK || !reply) return -1;
    AStatus* raw = nullptr;
    const auto header = AParcel_readStatusHeader(reply.get(), &raw);
    std::unique_ptr<AStatus, decltype(&AStatus_delete)> status(raw, AStatus_delete);
    if (header != STATUS_OK || !status || !AStatus_isOk(status.get())) return -1;
    int32_t version = 0;
    return AParcel_readInt32(reply.get(), &version) == STATUS_OK ? version : -1;
}

static int checkDevice(bool serve) {
    // AOSP waits indefinitely for these properties to exist. Do not invoke
    // the factory before init has populated its own property areas.
    for (const char* name : {"ro.build.version.release", "ro.build.version.security_patch",
                             "ro.vendor.build.security_patch"}) {
        if (!__system_property_find(name)) {
            std::fprintf(stderr, "KeyMint missing property=%s\n", name);
            return 1;
        }
    }
    std::fputs("KeyMint step=create\n", stderr);
    auto device = km::CreateKeyMintDevice(km::SecurityLevel::SOFTWARE);
    if (!device) return fail("create");
    std::fputs("KeyMint step=parcel\n", stderr);
    std::unique_ptr<AParcel, decltype(&AParcel_delete)> parcel(AParcel_create(), AParcel_delete);
    if (!parcel) return fail("parcel");
    std::fputs("KeyMint step=write\n", stderr);
    binder_status_t status = writeDevice(parcel.get(), device);
    if (status != STATUS_OK) return fail("write", status);
    status = AParcel_setDataPosition(parcel.get(), 0);
    if (status != STATUS_OK) return fail("rewind", status);
    AIBinder* raw = nullptr;
    std::fputs("KeyMint step=read\n", stderr);
    status = AParcel_readStrongBinder(parcel.get(), &raw);
    std::unique_ptr<AIBinder, decltype(&AIBinder_decStrong)> binder(raw, AIBinder_decStrong);
    if (status != STATUS_OK || !binder) return fail("read", status);
    const auto* clazz = AIBinder_getClass(binder.get());
    const char* descriptor = clazz ? AIBinder_Class_getDescriptor(clazz) : nullptr;
    if (!descriptor || std::strcmp(descriptor, "android.hardware.security.keymint.IKeyMintDevice") ||
        AIBinder_isRemote(binder.get())) return fail("identity");
    std::fputs("KeyMint step=ping\n", stderr);
    status = AIBinder_ping(binder.get());
    if (status != STATUS_OK) return fail("ping", status);
    const auto version = interfaceVersion(binder.get());
    std::fprintf(stderr, "KeyMint interface=%d\n", version);
    if (version != 5) return 22;
    if (!serve) {
        std::fputs("KeyMint step=release\n", stderr);
        return 0;
    }
    // Single thread, like the AOSP software service. Keep all strong
    // references alive while libbinder dispatches calls inside the Guest.
    if (!ABinderProcess_setThreadPoolMaxThreadCount(0)) return 23;
    const auto added = AServiceManager_addService(
        binder.get(), "android.hardware.security.keymint.IKeyMintDevice/default");
    if (added != EX_NONE) return 24;
    ABinderProcess_joinThreadPool();
    return 25;
}

int main(int argc, char** argv) {
    const bool serve = argc == 2 && !std::strcmp(argv[1], "--serve");
    if (argc != 1 && !serve) return 20;
    if (serve && (getuid() != 9999 || getgid() != 9999 || !getauxval(AT_SECURE))) return 21;
    const int status = checkDevice(serve);
    if (status != 0 || serve) return status;
    std::puts("OPENAVM_KEYMINT_V1 software=1 local=1 ping=0 version=5");
    return 0;
}
