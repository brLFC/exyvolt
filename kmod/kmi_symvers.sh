#!/data/data/com.termux/files/usr/bin/bash
# Generates a Module.symvers-formatted file from the GKI KMI symbols in Android's ABI file
# shipped inside the kernel tree (android/abi_gki_aarch64.stg): CRC, symbol name, and namespace.
#   kmod/kmi_symvers.sh <kernel-tree>/android/abi_gki_aarch64.stg > <out-dir>/kmi.symvers
# Pass via KBUILD_EXTRA_SYMBOLS (not as Module.symvers): vendor boot-module symbols absent from the
# KMI (get_fvmap_base, cal_*) then stay out of __versions with a modpost warning, and the kernel
# accepts them without CRC checks, matching the Exynos 2600 bundle.
# The .stg file does not record GPL status: emit EXPORT_SYMBOL_GPL for all, sufficient for GPL modules.
set -euo pipefail
[ -r "${1:-}" ] || { echo "usage: $0 <abi_gki_aarch64.stg>" >&2; exit 2; }
awk '
  /^elf_symbol \{/ { inb = 1; name = ""; crc = ""; ns = ""; next }
  inb && /^  name: /      { name = $2; gsub(/"/, "", name) }
  inb && /^  crc: /       { crc = $2 }
  inb && /^  namespace: / { ns = $2; gsub(/"/, "", ns) }
  inb && /^\}/ {
    inb = 0
    if (name == "" || crc !~ /^0x[0-9a-f]+$/) next
    h = substr(crc, 3); while (length(h) < 8) h = "0" h
    printf "0x%s\t%s\tvmlinux\tEXPORT_SYMBOL_GPL\t%s\n", h, name, ns
  }
' "$1"
