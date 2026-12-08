// SPDX-License-Identifier: GPL-2.0
/*
 * te_asv for Exynos 1580 (s5e8855), GKI kernel android15-6.6: read-only module for ASV groups.
 *
 * Performs only the same reads the kernel does at boot (asv_table_init in cal-if/s5e8855/asv_s5e8855.h):
 *  - cal_asv_get_grp() for the main domains;
 *  - secure SMC readsfr of the ASV table, struct asv_tbl_info (0x10009000..0x1000900C).
 * Does NOT read the chip ID table (0x10000000..: unique chip ID), words T4..T6 (0x1000F060/64), or
 * G-spec fused voltages (0x10009010..0x1000901C): their layout on this chip is not yet verified.
 * Writes nothing.
 */
#include <linux/module.h>
#include <linux/kernel.h>
#include <linux/printk.h>
#include <linux/arm-smccc.h>

extern int cal_asv_get_grp(unsigned int id);

#define TE_VCLK		0x0B040000	/* ACPM_VCLK_TYPE */
#define TE_SMC_CMD_REG	((unsigned long)-101)
#define TE_SFR_R(a)	((0x3UL << 30) | ((a) >> 2))
#define TE_ASV_BASE	0x10009000UL

/* IDs from acpm_dvfs_s5e8855.h. */
static const struct { unsigned int idx; const char *name; } te_dom[] = {
	{ 0, "MIF" }, { 1, "INT" }, { 2, "CPUCL0" }, { 3, "CPUCL1" }, { 4, "CPUCL2" },
	{ 5, "DSU" }, { 13, "G3D" },
};

/* ASV table (4 words): what asv_table_init reads via SMC. */
static const unsigned long te_sfr[] = {
	0x10009000UL, 0x10009004UL, 0x10009008UL, 0x1000900CUL,
};

static int __init te_asv_init(void)
{
	struct arm_smccc_res res;
	unsigned int i;

	pr_info("te_asv: inicio (so leitura)\n");
	for (i = 0; i < ARRAY_SIZE(te_dom); i++)
		pr_info("te_asv G %s %d\n", te_dom[i].name, cal_asv_get_grp(TE_VCLK | te_dom[i].idx));

	for (i = 0; i < ARRAY_SIZE(te_sfr); i++) {
		arm_smccc_smc(TE_SMC_CMD_REG, TE_SFR_R(te_sfr[i]), 0, 0, 0, 0, 0, 0, &res);
		pr_info("te_asv A 0x%02lx ret=%lu val=0x%08lx\n", te_sfr[i] - TE_ASV_BASE, res.a0,
			res.a0 ? 0UL : res.a2);
	}
	pr_info("te_asv: fim\n");
	return 0;
}

static void __exit te_asv_exit(void) { }

module_init(te_asv_init);
module_exit(te_asv_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("Leitura dos grupos ASV - Exynos 1580");
