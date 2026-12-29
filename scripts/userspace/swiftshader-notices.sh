#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Only for the pinned arm64 Android vk_swiftshader build with ReactorLLVM 16.
# Pass the checksum-verified SwiftShader source directory. Keep this output
# beside the source experiment, separate from the official Cuttlefish assets.
set -euo pipefail
export LC_ALL=C
[[ $# == 1 ]] || { echo "Usage: $0 SWIFTSHADER_SOURCE_DIR" >&2; exit 2; }
cd -- "$1"

notice() {
  local file
  for file in "$@"; do
    [[ -s "$file" ]] || { echo "Missing notice: $file" >&2; exit 1; }
    printf '\n--- %s ---\n' "$file"
    cat "$file"
  done
}

printf '%s\n' 'Google SwiftShader 8c473a111d30c193683b93600b6f571940800d08' \
  'https://github.com/google/swiftshader' \
  'Modified by OpenAVM for the Android NDK Vulkan HAL diagnostic build.' \
  'SwiftShader, Vulkan headers, Android headers, Marl, ASTC Encoder and SPIRV-Tools'
grep -rhE '^([*/ ]+)(Modifications )?Copyright (\([cC]\) )?[0-9]' \
  src include/{Android,vulkan,vk_video} third_party/marl/{include,src} \
  third_party/astc-encoder/Source third_party/SPIRV-Tools/{include,source} |
  sed -E 's|^[*/ ]+||; s/ All rights$/ All rights reserved./' | sort -u
notice AUTHORS.txt LICENSE.txt third_party/marl/LICENSE \
  third_party/astc-encoder/LICENSE.txt third_party/SPIRV-Tools/LICENSE

# Only SPIR-V headers and grammar data are inputs. Exclude the separate
# licenses for the XML registry, jsoncpp tool and project documentation.
printf '\n--- SPIRV-Headers (MIT) ---\n'
grep -rhE --include='*.h' --include='*.hpp*' --include='*.json' \
  '(Copyright:?|SPDX-FileCopyrightText:) (\(c\) )?[0-9]{4}' \
  third_party/SPIRV-Headers/include/spirv/unified1 |
  sed -E 's|^[*/ "]+||; s/",?$//' | sort -u
awk '/^---$/ { found=1; exit } { print } END { if (!found) exit 1 }' \
  third_party/SPIRV-Headers/LICENSE

printf '\n--- LLVM 16 and its bundled components ---\n'
llvm=third_party/llvm-16.0
support="$llvm/llvm/lib/Support"
notice "$llvm/LICENSE.TXT" "$llvm/llvm/include/llvm/Support/LICENSE.TXT"
printf '\nBLAKE3 is used under the Apache License 2.0 option.\n'
notice "$support/BLAKE3/LICENSE" "$support/COPYRIGHT.regex"

# Keep the original per-file notices. Stop at the closing comment before
# any implementation code. ConvertUTF has a separate Unicode notice.
for file in "$support"/{regcomp.c,regex_impl.h,regstrlcpy.c,xxhash.cpp,MD5.cpp,ConvertUTF.cpp} \
  include/Android/android/api-level.h; do
  printf '\n--- %s ---\n' "$file"
  awk 'NR > 80 { exit 1 } { print } /Copyright/ { seen=1 }
    seen && /\*\// { done=1; exit } END { if (!done) exit 1 }' "$file"
done
