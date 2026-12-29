# SPDX-License-Identifier: AGPL-3.0-only
# Sourced inside the patched AppOS build, after its path helpers are available.
# Link a Rust rlib rather than duplicating Rust runtimes in a static archive.
policy_dir="$OPENAVM_POLICY_BUILD/$target/release"
test -f "$policy_dir/libopenavm_policy.rlib"
policy_flags=(--extern "openavm_policy=$(appos_native_path "$policy_dir/libopenavm_policy.rlib")")
test -f "$OPENAVM_UBPF_BUILD/libubpf.a"
policy_flags+=(-L "native=$(appos_native_path "$OPENAVM_UBPF_BUILD")" -l static=ubpf)
# Different Cargo versions put dependencies in deps/ or in per-crate out/.
for dir in "$policy_dir"/{deps,build/*/*/out} "$OPENAVM_POLICY_BUILD"/release/{deps,build/*/*/out}; do
    [[ -d "$dir" ]] || continue
    policy_flags+=(-L "dependency=$(appos_native_path "$dir")")
done
