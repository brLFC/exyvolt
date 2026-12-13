// SPDX-License-Identifier: GPL-2.0
/*
 * te_rail for Exynos 2600 (s5e9965), GKI kernel android16-6.12.
 *
 * Read-only: dumps each PMIC regulator's state stored by ESCA firmware in PHY0 SRAM
 * (19 rails, struct regulator size 164 bytes with 30 per-domain request slots):
 *   te_rail R <rail> ch= vsel= en= base= ofs= cur= max= min= req= cold_en= cold= cold_v= ema= ppc= sync=
 *   te_rail Q <rail> <i> type= id= volt=
 * Voltages are in 6.25 mV steps.
 *
 * Reads byte-by-byte from device SRAM to avoid unaligned access faults and validates that the
 * entire table sits inside mapped non-secure ESCA SRAM before dereferencing.
 */
#include <linux/module.h>
#include <linux/kernel.h>
#include <linux/printk.h>
#include <linux/io.h>
#include <linux/err.h>

extern void *get_fvmap_base(void);
extern void __iomem *get_esca_dump_addr(u32 layer);
extern u32 get_esca_secure_size(void);

#define TE_REG_OFS_AT	0x1BD8	/* device-tree exynos-power-rail-dbg regulator-offset */
#define TE_SRAM_MAX	0x80000
#define TE_MAPPED_MAX	0x40000
#define TE_REQ_N	30
#define TE_REG_SIZE	164	/* 0xa4: 16-byte hdr + 30*4 requests + cold/ema/ppc/sync */

/* In firmware table order on s5e9965 (SM-S947B device tree). */
static const char * const te_rails[] = {
	"VDD_G3D0", "VDD_CAM", "VDD_MM0", "VDD_CPUCL0", "VDD_CPUCL3", "VDD_SRAM",
	"VDD_ALIVE", "VDD_MM1", "VDD_CPUCL1", "VDD_CPUCL2", "VDD_DSU", "VDD_NPU1",
	"VDD_INT", "VDD_MIF", "VDDQ_MEM_AP", "VDD2H_MEM", "VDD_NPU0", "VDD_ICPU",
	"VDD_G3D1",
};
#define TE_NRAIL	ARRAY_SIZE(te_rails)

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
	u32 sec, off, rel;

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
	sec = get_esca_secure_size();
	off = readl(fv + TE_REG_OFS_AT);
	pr_info("te_rail: sec=0x%x off=0x%x\n", sec, off);
	if (off < sec || (off & 3) || off >= TE_SRAM_MAX || (off - sec) + TE_NRAIL * TE_REG_SIZE > TE_MAPPED_MAX) {
		pr_info("te_rail: deslocamento fora do esperado, parando\n");
		goto out;
	}
	rel = off - sec;
	tbl = base + rel;

	for (i = 0; i < TE_NRAIL; i++) {
		const void __iomem *r = tbl + i * TE_REG_SIZE;

		req = te_rd(r, 15, 1);
		pr_info("te_rail R %s ch=%u vsel=0x%04x/0x%02x en=0x%04x base=%u ofs=%u cur=%u max=%u min=%u req=%u cold_en=%u cold=%u cold_v=%u ema=0x%08x ppc=0x%08x sync=0x%08x\n",
			te_rails[i], te_rd(r, 0, 1), te_rd(r, 2, 2), te_rd(r, 4, 1), te_rd(r, 6, 2),
			te_rd(r, 10, 1), te_rd(r, 11, 1), te_rd(r, 12, 1), te_rd(r, 13, 1), te_rd(r, 14, 1),
			req, te_rd(r, 0x88, 1), te_rd(r, 0x89, 1), te_rd(r, 0x8a, 1), te_rd(r, 0x8c, 4),
			te_rd(r, 0x9c, 4), te_rd(r, 0xa0, 4));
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

static void __exit te_rail_exit(void) { }

module_init(te_rail_init);
module_exit(te_rail_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("Leitura do estado dos reguladores na SRAM do ESCA");
