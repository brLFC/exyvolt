// SPDX-License-Identifier: GPL-2.0
/*
 * te_rail for Exynos 2400 (s5e9945), GKI kernel android14-6.1.
 *
 * Read-only. On 2400 the power firmware is ACPM, which does not expose the ESCA regulator table
 * (used on 2600 and 1580): per PMIC rail it only records the highest requested voltage and the DVFS
 * domain that requested it. This is struct acpm_idle_data from SM-S926B's power-rail-dbg: 12 pairs
 * {req_id, volt} inside fvmap at 0x1BE0 (device-tree power-rail-offset). One line per rail:
 *   te_rail V <rail> volt=<6.25 mV steps> id=<domain> dom=<domain name> own=<1|0>
 * own=1: domain is powered by this rail (device-tree power-rails); own=0: rail is held by another
 * domain's voltage minlock ("by voltage minlock" in power-rail-dbg).
 * Reads byte by byte within the fvmap window.
 */
#include <linux/module.h>
#include <linux/kernel.h>
#include <linux/printk.h>
#include <linux/io.h>
#include <linux/bits.h>
#include <linux/build_bug.h>
#include <linux/sizes.h>

extern void *get_fvmap_base(void);

#define TE_WINDOW	SZ_8K	/* cal-if FVMAP_SIZE */
#define TE_IDLE_AT	0x1BE0	/* device-tree power-rail-offset */

/* SM-S926B device-tree dvfs-domain-names; "UNDEF" entries remain NULL. */
static const char * const te_doms[57] = {
	[0] = "DVFS_MIF", [1] = "DVFS_INT", [6] = "DVFS_NPU0", [7] = "DVFS_NPU1", [11] = "DVFS_AUD",
	[14] = "DVFS_INTCAM", [15] = "DVFS_CAM", [16] = "DVFS_DISP", [17] = "DVFS_CSIS",
	[18] = "DVFS_ISP", [19] = "DVFS_MFC", [20] = "DVFS_MFD", [21] = "DVFS_INTSCI",
	[22] = "DVFS_ICPU", [23] = "DVFS_DSP", [24] = "DVFS_DNC", [26] = "DVFS_ALIVE",
	[27] = "DVFS_CHUB", [28] = "DVFS_VTS", [29] = "DVFS_HSI0", [30] = "DVFS_UFD",
	[31] = "DVFS_CHUBVTS", [32] = "DVFS_UNPU", [34] = "DVFS_IP_DSU", [35] = "DVFS_IP_CPUCL0",
	[39] = "DVFS_IP_CPUCL1_LF", [41] = "DVFS_IP_CPUCL1_HF", [43] = "DVFS_IP_CPUCL2",
	[45] = "DVFS_IP_G3D", [56] = "IDLE_VOLT_ID",
};

#define D(x)	BIT_ULL(x)

/* In struct order (power-rail-names), with each rail's owned domains (power-rails). */
static const struct {
	const char *name;
	u64 doms;
} te_rails[] = {
	{ "VDD_CPUCL0",    D(35) | D(56) },
	{ "VDD_CPUCL1_LF", D(39) | D(56) },
	{ "VDD_CPUCL1_HF", D(41) | D(56) },
	{ "VDD_ALIVE",     D(26) | D(27) | D(28) | D(29) | D(30) | D(31) | D(32) | D(56) },
	{ "VDD_CPUCL2",    D(43) | D(56) },
	{ "VDD_G3D",       D(45) | D(56) },
	{ "VDD_MM",        D(7) | D(11) | D(16) | D(22) | D(56) },
	{ "VDD_NPU0",      D(6) | D(19) | D(20) | D(23) | D(24) | D(56) },
	{ "VDD_INT",       D(1) | D(14) | D(21) | D(56) },
	{ "VDD_MIF",       D(0) | D(56) },
	{ "VDD_DSU",       D(34) | D(56) },
	{ "VDD_CAM",       D(15) | D(17) | D(18) | D(56) },
};
#define TE_NRAIL	ARRAY_SIZE(te_rails)

static int __init te_rail_init(void)
{
	void __iomem *fv = (void __iomem *)get_fvmap_base();
	const void __iomem *p;
	unsigned int i, id, volt;
	const char *dom;

	BUILD_BUG_ON(TE_IDLE_AT + 2 * TE_NRAIL > TE_WINDOW);

	pr_info("te_rail: inicio (so leitura)\n");
	if (!fv) {
		pr_info("te_rail: sem fvmap\n");
		goto out;
	}
	p = fv + TE_IDLE_AT;
	for (i = 0; i < TE_NRAIL; i++) {
		id = readb(p + 2 * i);
		volt = readb(p + 2 * i + 1);
		dom = id < ARRAY_SIZE(te_doms) && te_doms[id] ? te_doms[id] : "?";
		pr_info("te_rail V %s volt=%u id=%u dom=%s own=%d\n", te_rails[i].name, volt, id, dom,
			id < 64 && (te_rails[i].doms & BIT_ULL(id)) ? 1 : 0);
	}
out:
	pr_info("te_rail: fim\n");
	return 0;
}

static void __exit te_rail_exit(void)
{
}

module_init(te_rail_init);
module_exit(te_rail_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("Leitura da tensao de cada trilho na fvmap do ACPM");
