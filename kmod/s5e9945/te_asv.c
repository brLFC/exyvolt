// SPDX-License-Identifier: GPL-2.0
/*
 * te_asv for Exynos 2400 (s5e9945), GKI kernel android14-6.1: read-only module for ASV groups
 * and fused silicon characterization words.
 *
 * Performs only the same reads the kernel does at boot (asv_table_init in cal-if/s5e9945/asv_s5e9945.h):
 *  - cal_asv_get_grp() for the main domains;
 *  - secure SMC readsfr of the ASV table (0x10009000..0x1000900C), T0 (0x10009010), and
 *    T1 (0x1000A048);
 *  - readl of 0x10000018, 0x10000028, and 0x1000002C (T2..T7), the only words in that block read by
 *    asv_table_init outside the chip ID table.
 * Does NOT read 0x10000000..0x10000017 (unique chip ID and test date) or 0x1C..0x24, which the
 * kernel does not use and whose contents are unknown. Writes nothing.
 */
#include <linux/module.h>
#include <linux/kernel.h>
#include <linux/printk.h>
#include <linux/io.h>
#include <linux/arm-smccc.h>

extern int cal_asv_get_grp(unsigned int id);

#define TE_VCLK		0x0B040000
#define TE_SMC_CMD_REG	((unsigned long)-101)
#define TE_SFR_R(a)	((0x3UL << 30) | ((a) >> 2))
#define TE_ASV_BASE	0x10009000UL
#define TE_ID_BASE	0x10000000UL
#define TE_ID_MAP	0x18UL		/* maps 0x18..0x2F: excludes the chip ID table (0x00..0x17) */
#define TE_ID_MAP_SZ	0x18UL

/* T5/T6 at 0x18, T2/T4 at 0x28, T3/T7 at 0x2C (asv_s5e9945.h). */
static const unsigned int te_id_off[] = { 0x18, 0x28, 0x2C };

static const struct { unsigned int idx; const char *name; } te_dom[] = {
	{ 0, "MIF" }, { 1, "INT" }, { 2, "CPUCL0" }, { 3, "CPUCL1L" }, { 4, "CPUCL1H" },
	{ 5, "CPUCL2" }, { 8, "DSU" }, { 13, "G3D" },
};

/* ASV table (4 words), T0, and T1: what asv_table_init reads via SMC. */
static const unsigned long te_sfr[] = {
	0x10009000UL, 0x10009004UL, 0x10009008UL, 0x1000900CUL, 0x10009010UL, 0x1000A048UL,
};

static int __init te_asv_init(void)
{
	struct arm_smccc_res res;
	void __iomem *id;
	unsigned int i;

	pr_info("te_asv: inicio (so leitura)\n");
	for (i = 0; i < ARRAY_SIZE(te_dom); i++)
		pr_info("te_asv G %s %d\n", te_dom[i].name, cal_asv_get_grp(TE_VCLK | te_dom[i].idx));

	for (i = 0; i < ARRAY_SIZE(te_sfr); i++) {
		arm_smccc_smc(TE_SMC_CMD_REG, TE_SFR_R(te_sfr[i]), 0, 0, 0, 0, 0, 0, &res);
		pr_info("te_asv A 0x%02lx ret=%lu val=0x%08lx\n", te_sfr[i] - TE_ASV_BASE, res.a0,
			res.a0 ? 0UL : res.a2);
	}

	BUILD_BUG_ON(TE_ID_MAP < 0x18);
	id = ioremap(TE_ID_BASE + TE_ID_MAP, TE_ID_MAP_SZ);
	if (!id) {
		pr_info("te_asv: ioremap falhou\n");
	} else {
		for (i = 0; i < ARRAY_SIZE(te_id_off); i++)
			pr_info("te_asv I 0x%02x val=0x%08x\n", te_id_off[i], readl(id + te_id_off[i] - TE_ID_MAP));
		iounmap(id);
	}
	pr_info("te_asv: fim\n");
	return 0;
}

static void __exit te_asv_exit(void) { }

module_init(te_asv_init);
module_exit(te_asv_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("Leitura dos grupos ASV e fusiveis de caracterizacao - Exynos 2400");
