// SPDX-License-Identifier: GPL-2.0
/*
 * te_rail for Exynos 1580 (s5e8855), GKI kernel android15-6.6.
 *
 * Read-only: logs each PMIC rail's state stored by ESCA firmware in its SRAM (cal-if struct
 * regulator, with 20 requests per rail on 1580), matching the 2600 te_rail output format:
 *   te_rail R <rail> ch= vsel= en= base= ofs= cur= max= min= req= cold_en= cold= cold_v= ema= ppc= sync=
 *   te_rail Q <rail> <i> type= id= volt=      (one per DVFS domain request)
 * Voltages are in 6.25 mV steps.
 *
 * Table location (same path as SM-A566B kernel power-rail-dbg):
 *   - get_esca_dump_addr(0) returns the ioremap of ESCA PHY0 layer SRAM starting at 0x2041000,
 *     0x6000 past SRAM base (0x203B000): the first 0x6000 bytes are secure memory, unmapped;
 *   - the table offset relative to SRAM start is stored in fvmap at 0x17D4.
 * Validates that the entire table fits inside mapped SRAM before reading; otherwise aborts cleanly.
 * Reads byte by byte: SRAM is device memory where an unaligned access panics the kernel.
 */
#include <linux/module.h>
#include <linux/kernel.h>
#include <linux/printk.h>
#include <linux/io.h>
#include <linux/err.h>

extern void *get_fvmap_base(void);
extern void __iomem *get_esca_dump_addr(u32 layer);

#define TE_REG_OFS_AT	0x17D4	/* device-tree regulator-offset: where fvmap stores the table offset */
#define TE_SECURE	0x6000	/* s5e8855 power-rail-dbg SECURE_ACPM_SIZE */
#define TE_SRAM_SIZE	0x40000	/* PHY0 layer SRAM size (esca_phy0_layer reg) */
#define TE_REQ_N	20	/* s5e8855 REQ_VOLT_SIZE */
#define TE_REG_SIZE	128	/* sizeof(struct regulator) with 20 requests */

/* In firmware table order: SM-A566B device-tree power-rail-names. */
static const char * const te_rails[] = {
	"VDD_MIF", "VDD_CAM", "VDD_G3D", "VDD_NPU", "VDD_MCW_CP", "VDD_GNSS", "VDD_SRAM_PPC_MID",
	"VDD_SRAM_PPC_BIG", "VDD_WLBT", "VDD_CPUCL1_MID", "VDD_INT", "VDD_CPUCL0_LIT", "VDD_CPUCL2_BIG",
	"VDD_CP", "VDD_CPU_CP", "VDD_SRAM", "VDD_ALIVE",
};
#define TE_NRAIL	ARRAY_SIZE(te_rails)

/* n bytes (little-endian) starting at p + ofs, one readb per byte. */
static u32 te_rd(const void __iomem *p, unsigned int ofs, unsigned int n)
{
	u32 v = 0;
	unsigned int i;

	for (i = 0; i < n; i++)
		v |= (u32)readb(p + ofs + i) << (8 * i);
	return v;
}

static int __init te_rail_init(void)
{
	void __iomem *fv = (void __iomem *)get_fvmap_base();
	void __iomem *base, *tbl;
	unsigned int i, j, req;
	u32 off;

	pr_info("te_rail: inicio (so leitura)\n");
	if (!fv) {
		pr_info("te_rail: sem fvmap\n");
		goto out;
	}
	base = get_esca_dump_addr(0);
	if (IS_ERR_OR_NULL(base)) {
		pr_info("te_rail: sem endereco da SRAM do ESCA\n");
		goto out;
	}
	off = te_rd(fv, TE_REG_OFS_AT, 4);
	pr_info("te_rail: sec=0x%x off=0x%x\n", TE_SECURE, off);
	if (off < TE_SECURE || (off & 3) || off > TE_SRAM_SIZE - TE_NRAIL * TE_REG_SIZE) {
		pr_info("te_rail: deslocamento fora do esperado, parando\n");
		goto out;
	}
	tbl = base + (off - TE_SECURE);

	for (i = 0; i < TE_NRAIL; i++) {
		const void __iomem *r = tbl + i * TE_REG_SIZE;

		req = te_rd(r, 15, 1);
		pr_info("te_rail R %s ch=%u vsel=0x%04x/0x%02x en=0x%04x base=%u ofs=%u cur=%u max=%u min=%u req=%u cold_en=%u cold=%u cold_v=%u ema=0x%08x ppc=0x%08x sync=0x%08x\n",
			te_rails[i], te_rd(r, 0, 1), te_rd(r, 2, 2), te_rd(r, 4, 1), te_rd(r, 6, 2),
			te_rd(r, 10, 1), te_rd(r, 11, 1), te_rd(r, 12, 1), te_rd(r, 13, 1), te_rd(r, 14, 1),
			req, te_rd(r, 96, 1), te_rd(r, 97, 1), te_rd(r, 98, 1), te_rd(r, 100, 4),
			te_rd(r, 120, 4), te_rd(r, 124, 4));
		for (j = 0; j < req && j < TE_REQ_N; j++) {
			const void __iomem *q = r + 16 + j * 4;

			pr_info("te_rail Q %s %u type=%u id=%u volt=%u\n", te_rails[i], j,
				te_rd(q, 0, 1), te_rd(q, 1, 1), te_rd(q, 2, 1));
		}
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
MODULE_DESCRIPTION("Leitura do estado dos reguladores na SRAM do ESCA");
