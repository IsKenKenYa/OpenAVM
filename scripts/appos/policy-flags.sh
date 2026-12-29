# SPDX-License-Identifier: AGPL-3.0-only
# Sourced inside the patched AppOS build, after its path helpers are available.
# Link a Rust rlib rather than duplicating Rust runtimes in a static archive.
policy_dir="$OPENAVM_POLICY_BUILD/$target/release"
test -f "$policy_dir/libopenavm_policy.rlib"
policy_flags=(--extern "openavm_policy=$(appos_native_path "$policy_dir/libopenavm_policy.rlib")")
test -f "$OPENAVM_UBPF_BUILD/libubpf.a"
policy_flags+=(-L "native=$(appos_native_path "$OPENAVM_UBPF_BUILD")" -l static=ubpf)
if [[ "$target" == aarch64-linux-android ]]; then
    # Use the platform gralloc importer and its native handle ABI directly.
    display_src="$(dirname "$OPENAVM_POLICY_FLAGS")/display-buffer.c"
    display_obj="$(dirname "$OPENAVM_UBPF_BUILD")/display-buffer.o"
    "$APPOS_CLANG" --target=aarch64-linux-android34 -std=c11 -O2 -fPIC -fvisibility=hidden \
        -Wall -Werror -fstack-protector-strong -D_FORTIFY_SOURCE=2 \
        -c "$display_src" -o "$display_obj"
    policy_flags+=(-C "link-arg=$(appos_native_path "$display_obj")" -C link-arg=-lnativewindow)
fi
# Different Cargo versions put dependencies in deps/ or in per-crate out/.
for dir in "$policy_dir"/{deps,build/*/*/out} "$OPENAVM_POLICY_BUILD"/release/{deps,build/*/*/out}; do
    [[ -d "$dir" ]] || continue
    policy_flags+=(-L "dependency=$(appos_native_path "$dir")")
done
