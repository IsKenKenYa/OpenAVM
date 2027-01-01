#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Run once in the freshly extracted, SHA-256-verified AppOS source tree.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
[[ $# == 1 && -f "$1/ukernel/unpack/src/main.rs" ]] || { echo "usage: $0 AppOS-source" >&2; exit 2; }
cd "$1/ukernel"
patch --batch --forward --fuzz=0 -p1 < "$here/fast-digest.patch"
cp "$here/../../crates/openavm-userspace/src/stream_digest.rs" unpack/src/
cp "$here/openavm_input.rs" "$here/openavm_input_rules.rs" service/src/
patch --batch --forward --fuzz=0 -p1 < "$here/input-bridge.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/touchscreen.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/../userspace/appos-gsi.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/partition-apex.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/partition-limits.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/partition-stream.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/gsi-store.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/gsi-root.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/guest-vendor.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/cpuset.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/selinuxfs.patch"
cp "$here/openavm_vendor.rs" "$here/openavm_policy.rs" service/src/
cp "$here/openavm_gsi.rs" "$here/openavm_source.rs" unpack/src/
cp "$here/openavm_partitions.rs" "$here/apex_fstype.rs" "$here/openavm_audit.rs" unpack/src/
cp "$here/apex_fstype.rs" service/src/
cp "$here/openavm_extra.rs" service/src/
cp "$here/openavm_ubpf.rs" service/src/
cp "$here/openavm_sockops.rs" service/src/
cp "$here/openavm_net_readers.rs" service/src/
cp "$here/openavm_limits.rs" service/src/
cp "$here/openavm_xfrm.rs" service/src/
cp "$here/openavm_genl.rs" service/src/
cp "$here/openavm_netclass.rs" "$here/openavm_link_attrs.rs" service/src/
cp "$here/openavm_drm.rs" "$here/openavm_gem.rs" service/src/
cp "$here/openavm_shared.rs" "$here/openavm_ring.rs" "$here/openavm_ring_layout.rs" service/src/
cp "$here/legacy_packet.rs" service/src/
cp "$here/openavm_preview.rs" "$here/openavm_preview_frame.rs" service/src/
cp "$here/openavm_stream.rs" "$here/openavm_stream_frame.rs" service/src/
cp "$here/openavm_install.rs" "$here/openavm_install_request.rs" "$here/openavm-install.sh" service/src/
cp "$here/openavm_dns.rs" "$here/openavm_outbound.rs" "$here/openavm_ethernet.rs" service/src/
cd ..
patch --batch --forward --fuzz=0 -p1 < "$here/apex-erofs.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/extra.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/secureexec.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/exe-identity.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/ubpf.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/socket-hooks.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/process-limits.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/xfrm.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/net-class.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/egl-vendor.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/fd-mount.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/mount-origin.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/linear-drm.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/guest-ring.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/network-readers.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/memory-config.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/preview-capture.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/navigation.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/touch-display.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/host-dns.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/outbound-policy.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/ethernet-config.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/ipv4-events.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/generic-netlink.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/virtual-iface-sysctl.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/source-selection.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/network-region.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/fchmodat2.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/goldfish-display.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/goldfish-sync.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/goldfish-vk-map.patch"
patch --batch --forward --fuzz=0 -p1 < "$here/goldfish-asg.patch"
cp "$here/openavm_files.rs" "$here/openavm_source.rs" service/src/
patch --batch --forward --fuzz=0 -p1 < "$here/offline-files.patch"
