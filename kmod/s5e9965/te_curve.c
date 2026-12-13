// SPDX-License-Identifier: GPL-2.0
/*
 * te_curve for Exynos 2600 (s5e9965), GKI kernel android16-6.12.
 *
 * Per-point voltage curve for GPU (G3D) and CPU clusters (CPUCL0..CPUCL3), written directly into
 * ESCA SRAM fvmap tables read by firmware on every frequency transition.
 *
 * Parameters (all optional): per-point offsets in 6.25 mV steps, <= 0, in table order (highest to
 * lowest clock):
 *   g3d=15 values (G3D), cl0=19 (CPUCL0), cl1=19 (CPUCL1), cl2=19 (CPUCL2), cl3=27 (CPUCL3).
 * Loaded without parameters, operates read-only.
 *
 * Cap: -20 steps (-125 mV), 450 mV floor, no positive offsets. On unload, restores every point
 * that still holds the value written by this module.
 */
#include <linux/module.h>
#include <linux/moduleparam.h>
#include <linux/kernel.h>
#include <linux/printk.h>
#include <linux/io.h>
#include <linux/sizes.h>
#include <linux/stddef.h>
#include <linux/errno.h>

extern void *get_fvmap_base(void);

#define TE_WINDOW	SZ_8K
#define TE_STEP_UV	6250
#define TE_FLOOR	72	/* 450 mV */
#define TE_SANE		48	/* 300 mV */
#define TE_CEIL		208	/* 1.3 V */
#define TE_MAXLV	27
#define TE_CAP		20

static int g3d[TE_MAXLV], cl0[TE_MAXLV], cl1[TE_MAXLV], cl2[TE_MAXLV], cl3[TE_MAXLV];
static int g3d_n, cl0_n, cl1_n, cl2_n, cl3_n;
module_param_array(g3d, int, &g3d_n, 0444);
module_param_array(cl0, int, &cl0_n, 0444);
module_param_array(cl1, int, &cl1_n, 0444);
module_param_array(cl2, int, &cl2_n, 0444);
module_param_array(cl3, int, &cl3_n, 0444);

/* Exact s5e9965 (SM-S947B) fvmap frequencies (kHz), highest to lowest. */
static const u32 te_g3d_khz[] = {
	980000, 903000, 874000, 797000, 730000, 653000, 605000, 557000, 509000, 461000,
	408000, 356000, 298000, 226000, 180000,
};
static const u32 te_cl0_khz[] = {
	2764000, 2515000, 2458000, 2380000, 2054000, 1830000, 1708000, 1593000, 1497000, 1382000,
	1209000, 1113000, 998000, 902000, 796000, 730000, 618000, 400000, 267000,
};
static const u32 te_cl1_khz[] = {
	2764000, 2515000, 2458000, 2380000, 2054000, 1830000, 1708000, 1593000, 1497000, 1382000,
	1209000, 1113000, 998000, 902000, 796000, 730000, 618000, 400000, 267000,
};
static const u32 te_cl2_khz[] = {
	3264000, 3110000, 2956000, 2803000, 2707000, 2611000, 2496000, 2304000, 2092000, 1843000,
	1699000, 1603000, 1382000, 1104000, 902000, 802000, 754000, 400000, 267000,
};
static const u32 te_cl3_khz[] = {
	3901000, 3801000, 3705000, 3552000, 3513000, 3417000, 3321000, 3225000, 3149000, 3033000,
	2841000, 2745000, 2534000, 2342000, 2208000, 2112000, 1920000, 1699000, 1536000, 1344000,
	1152000, 1003000, 960000, 768000, 576000, 400000, 267000,
};

struct te_dom {
	const char *name;
	int idx;
	int nlv;
	unsigned int ofs;
	const u32 *khz;
	int *delta, *count;
	void __iomem *pt;
	u32 orig[TE_MAXLV], written[TE_MAXLV];
	bool touched[TE_MAXLV];
};

#define TE_DOM(n, i, o, tbl, d) \
	{ .name = n, .idx = i, .nlv = ARRAY_SIZE(tbl), .ofs = o, .khz = tbl, .delta = d, .count = &d##_n }

static struct te_dom doms[] = {
	TE_DOM("G3D", 10, 0x1354, te_g3d_khz, g3d),
	TE_DOM("CPUCL0", 2, 0x1024, te_cl0_khz, cl0),
	TE_DOM("CPUCL1", 3, 0x1098, te_cl1_khz, cl1),
	TE_DOM("CPUCL2", 4, 0x110C, te_cl2_khz, cl2),
	TE_DOM("CPUCL3", 5, 0x1180, te_cl3_khz, cl3),
};

static char te_status[128] = "carregando";
static bool te_valid;

static int table_get(char *buf, const struct kernel_param *kp)
{
	int n = 0, d, i;

	n += scnprintf(buf + n, PAGE_SIZE - n, "S %s\n", te_status);
	if (!te_valid)
		return n;
	for (d = 0; d < ARRAY_SIZE(doms); d++) {
		struct te_dom *m = &doms[d];

		for (i = 0; i < m->nlv; i++) {
			u32 cur = readl(m->pt + i * 4);

			n += scnprintf(buf + n, PAGE_SIZE - n, "P %s %d %u %u %u\n", m->name, i,
				       cur & 0xffffff, (m->orig[i] >> 24) * TE_STEP_UV,
				       (cur >> 24) * TE_STEP_UV);
		}
	}
	return n;
}

static int table_set(const char *val, const struct kernel_param *kp)
{
	return -EPERM;
}

static const struct kernel_param_ops table_ops = { .set = table_set, .get = table_get };
module_param_cb(table, &table_ops, NULL, 0444);

static int __init te_curve_init(void)
{
	void __iomem *base = (void __iomem *)get_fvmap_base();
	int d, i, applied = 0;

	if (!base) {
		snprintf(te_status, sizeof(te_status), "erro sem endereco da tabela");
		pr_info("te_curve: %s\n", te_status);
		return 0;
	}

	/* 1) verify every domain table before touching SRAM */
	for (d = 0; d < ARRAY_SIZE(doms); d++) {
		struct te_dom *m = &doms[d];

		if (m->ofs + m->nlv * 4 > TE_WINDOW) {
			snprintf(te_status, sizeof(te_status), "erro %s deslocamento 0x%x", m->name, m->ofs);
			pr_info("te_curve: %s\n", te_status);
			return 0;
		}
		m->pt = base + m->ofs;
		for (i = 0; i < m->nlv; i++) {
			m->orig[i] = readl(m->pt + i * 4);
			if ((m->orig[i] & 0xffffff) != m->khz[i] ||
			    (m->orig[i] >> 24) < TE_SANE || (m->orig[i] >> 24) > TE_CEIL) {
				snprintf(te_status, sizeof(te_status), "erro %s ponto %d: %u kHz %u uV",
					 m->name, i, m->orig[i] & 0xffffff, (m->orig[i] >> 24) * TE_STEP_UV);
				pr_info("te_curve: %s\n", te_status);
				return 0;
			}
		}
		if (*m->count != 0 && *m->count != m->nlv) {
			snprintf(te_status, sizeof(te_status), "erro %s pede %d valores, recebeu %d",
				 m->name, m->nlv, *m->count);
			pr_info("te_curve: %s\n", te_status);
			return 0;
		}
		for (i = 0; i < *m->count; i++) {
			if (m->delta[i] > 0 || m->delta[i] < -TE_CAP) {
				snprintf(te_status, sizeof(te_status), "erro %s ponto %d: %d fora de -%d..0",
					 m->name, i, m->delta[i], TE_CAP);
				pr_info("te_curve: %s\n", te_status);
				return 0;
			}
		}
	}
	te_valid = true;

	/* 2) apply requested steps */
	for (d = 0; d < ARRAY_SIZE(doms); d++) {
		struct te_dom *m = &doms[d];

		for (i = 0; i < *m->count; i++) {
			int step = m->orig[i] >> 24;
			int ns = step + m->delta[i];

			if (m->delta[i] == 0)
				continue;
			if (ns < TE_FLOOR)
				ns = TE_FLOOR;
			if (ns >= step)
				continue;
			m->written[i] = (m->orig[i] & 0x00ffffff) | ((u32)ns << 24);
			writel(m->written[i], m->pt + i * 4);
			m->touched[i] = true;
			applied++;
		}
	}
	snprintf(te_status, sizeof(te_status), "ok %d pontos gravados", applied);
	pr_info("te_curve: %s\n", te_status);
	return 0;
}

static void __exit te_curve_exit(void)
{
	int d, i, kept = 0, changed = 0;

	if (!te_valid)
		return;
	for (d = 0; d < ARRAY_SIZE(doms); d++) {
		struct te_dom *m = &doms[d];

		for (i = 0; i < m->nlv; i++) {
			if (!m->touched[i])
				continue;
			if (readl(m->pt + i * 4) == m->written[i]) {
				writel(m->orig[i], m->pt + i * 4);
				kept++;
			} else {
				changed++;
			}
		}
	}
	pr_info("te_curve: removido: %d pontos restaurados, %d mudados por fora (deixados)\n", kept, changed);
}

module_init(te_curve_init);
module_exit(te_curve_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("Curva de tensao por ponto da CPU e da GPU (fvmap)");
