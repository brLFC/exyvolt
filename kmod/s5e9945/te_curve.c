// SPDX-License-Identifier: GPL-2.0
/*
 * te_curve for Exynos 2400 (s5e9945), GKI kernel android14-6.1.
 *
 * Per-point voltage curve for CPU (CPUCL0, CPUCL1L, CPUCL1H, CPUCL2) and GPU (G3D), written directly
 * into the ACPM SRAM fvmap table that firmware reads on every frequency transition.
 *
 * Parameters (all optional): per-point offsets in 6.25 mV steps, <= 0, in table order (highest to
 * lowest clock):
 *   g3d=12 values (G3D), cl0=15 (CPUCL0), cl1=16 (CPUCL1L), cl2=19 (CPUCL1H), cl3=22 (CPUCL2).
 * Loaded without parameters, operates read-only.
 *
 * Before writing, validates EVERY domain:
 *   - domain id and level count in the fvmap header;
 *   - entire table inside the fvmap window and past the header area;
 *   - every point's frequency matches the S926BXXUHEZIF firmware ECT in exact order;
 *   - every point's voltage lies between 300 mV and 1.3 V.
 * On any mismatch, nothing is written and the "table" sysfs param dumps what was read (one H line
 * per domain and X lines per point) for the support log.
 * Cap: -20 steps (-125 mV) on GPU and CPU, 450 mV floor, no positive offsets. On unload, restores
 * every point that still holds the value written by this module.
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

#define TE_WINDOW	SZ_8K	/* cal-if FVMAP_SIZE */
#define TE_HDR_SIZE	52	/* sizeof(struct fvmap_header) */
#define TE_HDR_AREA	((13 + 1) * TE_HDR_SIZE)	/* headers up through G3D (index 13) */
#define TE_STEP_UV	6250
#define TE_FLOOR	72	/* 450 mV: lowest voltage this module will write */
#define TE_SANE		48	/* 300 mV: below this, the read entry is not a stock voltage */
#define TE_CEIL		208	/* 1.3 V */
#define TE_MAXLV	22
#define TE_CAP		20

struct te_fvmap_header {
	unsigned char domain_id, num_of_lv, num_of_members, num_of_pll, num_of_mux, num_of_div;
	unsigned short o_famrate;
	unsigned char init_lv, num_of_child, parent_id, parent_offset;
	unsigned short block_addr[3], o_members, o_ratevolt, o_tables;
	unsigned int init_rate, min_rate, max_rate;
	unsigned char child_id[12], copy_col;
};

static int g3d[TE_MAXLV], cl0[TE_MAXLV], cl1[TE_MAXLV], cl2[TE_MAXLV], cl3[TE_MAXLV];
static int g3d_n, cl0_n, cl1_n, cl2_n, cl3_n;
module_param_array(g3d, int, &g3d_n, 0444);
module_param_array(cl0, int, &cl0_n, 0444);
module_param_array(cl1, int, &cl1_n, 0444);
module_param_array(cl2, int, &cl2_n, 0444);
module_param_array(cl3, int, &cl3_n, 0444);

/* Frequency (kHz) of each level in the S926BXXUHEZIF firmware ECT, highest to lowest. */
static const u32 te_g3d_khz[] = {
	1109000, 1095000, 937000, 883000, 806000, 710000, 648000, 545000, 456000, 350000, 252000, 80000,
};
static const u32 te_cl0_khz[] = {
	2112000, 2016000, 1959000, 1805000, 1728000, 1632000, 1536000, 1344000, 1248000, 960000,
	768000, 653000, 576000, 400000, 267000,
};
static const u32 te_cl1_khz[] = {
	2592000, 2496000, 2400000, 2304000, 2208000, 2112000, 2016000, 1728000, 1632000, 1344000,
	1248000, 960000, 672000, 576000, 400000, 267000,
};
static const u32 te_cl2_khz[] = {
	2900000, 2804000, 2707000, 2592000, 2496000, 2400000, 2304000, 2208000, 2112000, 2016000,
	1728000, 1536000, 1344000, 1248000, 960000, 672000, 576000, 400000, 267000,
};
static const u32 te_cl3_khz[] = {
	3207000, 3110000, 3014000, 2919000, 2804000, 2688000, 2496000, 2304000, 2112000, 2016000,
	1728000, 1632000, 1440000, 1248000, 1152000, 1056000, 960000, 806000, 672000, 576000,
	400000, 267000,
};

struct te_dom {
	const char *name;
	int idx;
	const u32 *khz;
	int nlv;
	int *delta, *count;
	/* read at load time */
	unsigned int hid, hlv, hov;
	int nread, bad;
	const char *why;	/* NULL = verified */
	void __iomem *pt;
	u32 orig[TE_MAXLV], written[TE_MAXLV];
	bool touched[TE_MAXLV];
};

#define TE_DOM(n, i, tbl, d) \
	{ .name = n, .idx = i, .khz = tbl, .nlv = ARRAY_SIZE(tbl), .delta = d, .count = &d##_n, .bad = -1 }

static struct te_dom doms[] = {
	TE_DOM("G3D", 13, te_g3d_khz, g3d),
	TE_DOM("CPUCL0", 2, te_cl0_khz, cl0),
	TE_DOM("CPUCL1L", 3, te_cl1_khz, cl1),
	TE_DOM("CPUCL1H", 4, te_cl2_khz, cl2),
	TE_DOM("CPUCL2", 5, te_cl3_khz, cl3),
};

static char te_status[128] = "carregando";
static bool te_valid;

static int table_get(char *buf, const struct kernel_param *kp)
{
	int n = 0, d, i;

	n += scnprintf(buf + n, PAGE_SIZE - n, "S %s\n", te_status);
	for (d = 0; d < ARRAY_SIZE(doms); d++) {
		struct te_dom *m = &doms[d];

		n += scnprintf(buf + n, PAGE_SIZE - n, "H %s idx=%d id=%u lv=%u ov=0x%x %s\n", m->name,
			       m->idx, m->hid, m->hlv, m->hov, m->why ? m->why : "ok");
	}
	for (d = 0; d < ARRAY_SIZE(doms); d++) {
		struct te_dom *m = &doms[d];

		for (i = 0; i < m->nread; i++) {
			if (te_valid) {
				u32 cur = readl(m->pt + i * 4);

				n += scnprintf(buf + n, PAGE_SIZE - n, "P %s %d %u %u %u\n", m->name, i,
					       cur & 0xffffff, (m->orig[i] >> 24) * TE_STEP_UV,
					       (cur >> 24) * TE_STEP_UV);
			} else {
				n += scnprintf(buf + n, PAGE_SIZE - n, "X %s %d %u %u\n", m->name, i,
					       m->orig[i] & 0xffffff, (m->orig[i] >> 24) * TE_STEP_UV);
			}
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

/* Reads a domain's header and entries and validates everything; returns NULL on match or reason string. */
static const char *te_check(struct te_dom *m, void __iomem *base)
{
	void __iomem *hdr = base + m->idx * TE_HDR_SIZE;
	int i;

	m->hid = readb(hdr + offsetof(struct te_fvmap_header, domain_id));
	m->hlv = readb(hdr + offsetof(struct te_fvmap_header, num_of_lv));
	m->hov = readw(hdr + offsetof(struct te_fvmap_header, o_ratevolt));
	if (m->hid != m->idx)
		return "id";
	if (m->hov % 4 || m->hov < TE_HDR_AREA || m->hov + min_t(unsigned int, m->hlv, TE_MAXLV) * 4 > TE_WINDOW)
		return "deslocamento";

	/* Read what the header claims is there (up to TE_MAXLV), for logging even on mismatch. */
	m->pt = base + m->hov;
	m->nread = min_t(int, m->hlv, TE_MAXLV);
	for (i = 0; i < m->nread; i++)
		m->orig[i] = readl(m->pt + i * 4);

	if (m->hlv != m->nlv)
		return "niveis";
	for (i = 0; i < m->nlv; i++) {
		if ((m->orig[i] & 0xffffff) != m->khz[i]) {
			m->bad = i;
			return "frequencia";
		}
		if ((m->orig[i] >> 24) < TE_SANE || (m->orig[i] >> 24) > TE_CEIL) {
			m->bad = i;
			return "tensao";
		}
	}
	return NULL;
}

static int __init te_curve_init(void)
{
	void __iomem *base = (void __iomem *)get_fvmap_base();
	struct te_dom *bad = NULL;
	int d, i, applied = 0;

	BUILD_BUG_ON(ARRAY_SIZE(te_g3d_khz) > TE_MAXLV);
	BUILD_BUG_ON(ARRAY_SIZE(te_cl0_khz) > TE_MAXLV);
	BUILD_BUG_ON(ARRAY_SIZE(te_cl1_khz) > TE_MAXLV);
	BUILD_BUG_ON(ARRAY_SIZE(te_cl2_khz) > TE_MAXLV);
	BUILD_BUG_ON(ARRAY_SIZE(te_cl3_khz) > TE_MAXLV);

	if (!base) {
		snprintf(te_status, sizeof(te_status), "erro sem endereco da tabela");
		pr_info("te_curve: %s\n", te_status);
		return 0;
	}

	/* 1) verify all domains before writing anything */
	for (d = 0; d < ARRAY_SIZE(doms); d++) {
		doms[d].why = te_check(&doms[d], base);
		if (doms[d].why && !bad)
			bad = &doms[d];
	}
	if (bad) {
		if (bad->bad >= 0)
			snprintf(te_status, sizeof(te_status), "erro %s %s no ponto %d: %u kHz %u uV (esperado %u kHz)",
				 bad->name, bad->why, bad->bad, bad->orig[bad->bad] & 0xffffff,
				 (bad->orig[bad->bad] >> 24) * TE_STEP_UV, bad->khz[bad->bad]);
		else
			snprintf(te_status, sizeof(te_status), "erro %s %s: id=%u lv=%u ov=0x%x (esperado id=%d lv=%d)",
				 bad->name, bad->why, bad->hid, bad->hlv, bad->hov, bad->idx, bad->nlv);
		pr_info("te_curve: %s\n", te_status);
		return 0;
	}
	for (d = 0; d < ARRAY_SIZE(doms); d++) {
		struct te_dom *m = &doms[d];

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

	/* 2) write */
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
MODULE_DESCRIPTION("Curva de tensao por ponto da CPU e da GPU (fvmap) - Exynos 2400");
