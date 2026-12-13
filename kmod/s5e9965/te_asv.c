// SPDX-License-Identifier: GPL-2.0
/*
 * te_asv for Exynos 2600 (s5e9965), GKI kernel android16-6.12: read-only ASV & characterization
 * fuse reader.
 *
 * Reads:
 *  - cal_asv_get_grp() for the 8 main DVFS domains (MIF, INT, CPUCL0..3, DSU, G3D);
 *  - secure SMC readsfr of the 8-word ASV / G-spec fuse table (0x10009000..0x1000901C);
 *  - chip characterization words 0x10000018..0x10000038 (excludes 0x00..0x14 unique lot/serial ID).
 * Strictly read-only; writes nothing.
 */
#include <linux/module.h>
#include <linux/kernel.h>
#include <linux/printk.h>
#include <linux/io.h>
#include <linux/arm-smccc.h>

extern int cal_asv_get_grp(unsigned int id);

#define TE_VCLK		0x0B040000	/* ACPM/ESCA VCLK domain type */
#define TE_SMC_CMD_REG	((unsigned long)-101)
#define TE_SFR_R(a)	((0x3UL << 30) | ((a) >> 2))
#define TE_ASV_BASE	0x10009000UL
#define TE_CHIPID_BASE	0x10000018UL
#define TE_CHIPID_SIZE	0x24UL		/* 9 words: 0x18..0x38 */

/* Domain IDs from s5e9965 cal-if / profiler device tree. */
static const struct { unsigned int idx; const char *name; } te_dom[] = {
	{ 0, "MIF" }, { 1, "INT" }, { 2, "CPUCL0" }, { 3, "CPUCL1" },
	{ 4, "CPUCL2" }, { 5, "CPUCL3" }, { 8, "DSU" }, { 10, "G3D" },
};

static int __init te_asv_init(void)
{
	struct arm_smccc_res res;
	void __iomem *cid;
	unsigned int i, ofs;

	pr_info("te_asv: inicio (so leitura)\n");
	for (i = 0; i < ARRAY_SIZE(te_dom); i++)
		pr_info("te_asv G %s %d\n", te_dom[i].name, cal_asv_get_grp(TE_VCLK | te_dom[i].idx));

	for (ofs = 0; ofs <= 0x1c; ofs += 4) {
		arm_smccc_smc(TE_SMC_CMD_REG, TE_SFR_R(TE_ASV_BASE + ofs), 0, 0, 0, 0, 0, 0, &res);
		pr_info("te_asv A 0x%02x ret=%lu val=0x%08lx\n", ofs, res.a0, res.a0 ? 0UL : res.a2);
	}

	cid = ioremap(TE_CHIPID_BASE, TE_CHIPID_SIZE);
	if (!cid) {
		pr_info("te_asv: ioremap falhou\n");
	} else {
		for (ofs = 0; ofs < TE_CHIPID_SIZE; ofs += 4)
			pr_info("te_asv I 0x%02x val=0x%08x\n", 0x18 + ofs, readl(cid + ofs));
		iounmap(cid);
	}

	pr_info("te_asv: fim\n");
	return 0;
}

static void __exit te_asv_exit(void) { }

module_init(te_asv_init);
module_exit(te_asv_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("Leitura dos grupos ASV e fusiveis de caracterizacao");
