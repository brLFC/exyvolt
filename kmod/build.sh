#!/data/data/com.termux/files/usr/bin/bash
# Builds an ExyVolt kernel module bundle out-of-tree on Termux.
#
#   kmod/build.sh <kernel-source-tree> <kernel-out-dir> <KERNELRELEASE> <target...>
#
# Targets: gki_defconfig | olddefconfig | modules_prepare | M=<module-dir> modules
# The kernel source tree stays clean (all outputs go to O=). BTF generation and SELinux are
# disabled on the make command line only so .config (and struct module layout) stays intact.
# asn1_compiler is disabled too (only needed for vmlinux X.509): on Android, sys/types.h pulls
# <linux/types.h>, which -I include would resolve to the internal kernel header.
#
# Recipe for android14-6.1 (Exynos 2400), starting from device config (zcat /proc/config.gz):
#   1) gki_defconfig; append device config to <out>/.config; olddefconfig. Any leftover option not
#      present on the device is set to "# CONFIG_X is not set", then run olddefconfig again.
#   2) modules_prepare
#   3) kmod/kmi_symvers.sh <tree>/android/abi_gki_aarch64.stg > <out>/kmi.symvers (KMI CRCs)
#   4) M=kmod/s5e9945 KBUILD_EXTRA_SYMBOLS=<out>/kmi.symvers modules
# Without step 3, __versions is empty and the kernel checks no CRCs.
#
# Recipe for android15-6.6 (Exynos 1580), from SM-A566B kernel source and A566E support-log config,
# with KERNELRELEASE 6.6.127-android15-8-abA566EXXUEDZJ1-4k: steps 1-3 identical, then:
#   4) M=kmod/s5e8855 KBUILD_EXTRA_SYMBOLS=<out>/kmi.symvers KBUILD_MODPOST_WARN=1 modules
# 6.6 modpost rejects vendor boot-module symbols (get_fvmap_base, cal_*) absent from the KMI; with
# KBUILD_MODPOST_WARN=1 they stay unversioned and the kernel only verifies that they exist.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
ks=$1 ko=$2 rel=$3
shift 3
export PATH="$here/host/bin:$PATH"
exec make -C "$ks" O="$ko" ARCH=arm64 LLVM=1 \
  HOSTCFLAGS="-I$here/host/include -I$PREFIX/include -Dbcmp=memcmp" \
  HOSTLDFLAGS="-L$PREFIX/lib" \
  KERNELRELEASE="$rel" \
  CONFIG_DEBUG_INFO_BTF= CONFIG_DEBUG_INFO_BTF_MODULES= CONFIG_SECURITY_SELINUX= CONFIG_ASN1= \
  "$@"
