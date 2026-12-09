// SPDX-License-Identifier: GPL-2.0
/*
 * te_rail for Exynos 1480 (s5e8845), GKI kernel android14-6.1.
 *
 * Read-only. On s5e8845, power-rail-dbg reads struct acpm_idle_data inside fvmap at 0x17E0
 * (device-tree exynos-power-rail-dbg/power-rail-offset): 7 pairs {req_id, volt} recording the
 * highest requested voltage and requesting DVFS domain per PMIC rail. One line per rail:
 *   te_rail V <rail> volt=<6.25 mV steps> id=<domain> dom=<domain name> own=<1|0>
 * own=1: domain is powered by this rail (s5e8845-esca.dtsi power-rails); own=0: rail is held by
 * another domain's voltage minlock ("by voltage minlock" in power-rail-dbg).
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
#define TE_IDLE_AT	0x17E0	/* device-tree power-rail-offset (s5e8845-esca.dtsi) */

/* SM-A556E / s5e8845-esca.dtsi dvfs-domain-names; "UNDEF" entries remain NULL. */
static const char * const te_doms[36] = {
	[0] = "DVFS_MIF", [1] = "DVFS_INT", [5] = "DVFS_NPU", [6] = "DVFS_DNC", [7] = "DVFS_AUD",
	[13] = "DVFS_DISP", [14] = "DVFS_INTCAM", [15] = "DVFS_CAM", [16] = "DVFS_ISP",
	[17] = "DVFS_MFC", [18] = "DVFS_CSIS", [19] = "DVFS_ICPU", [20] = "DVFS_INTSCI",
	[23] = "DVFS_DSU", [24] = "DVFS_CPUCL0", [27] = "DVFS_CPUCL1", [28] = "DVFS_IP_G3D",
	[35] = "IDLE_VOLT_ID",
};

#define D(x)	BIT_ULL(x)

/* In struct order (power-rail-names), with each rail's owned domains (s5e8845-esca.dtsi). */
static const struct {
	const char *name;
	u64 doms;
} te_rails[] = {
	{ "VDD_MIF",    D(0) | D(35) },
	{ "VDD_CAM",    D(15) | D(18) | D(16) | D(35) },
	{ "VDD_G3D",    D(28) | D(35) },
	{ "VDD_NPU",    D(5) | D(6) | D(35) },
	{ "VDD_CPUCL1", D(27) | D(35) },
	{ "VDD_CPUCL0", D(24) | D(23) | D(35) },
	{ "VDD_INT",    D(1) | D(13) | D(17) | D(20) | D(14) | D(7) | D(19) | D(35) },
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
MODULE_DESCRIPTION("Leitura da tensao de cada trilho na fvmap - Exynos 1480");
