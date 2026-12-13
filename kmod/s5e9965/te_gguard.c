// SPDX-License-Identifier: GPL-2.0
/*
 * te_gguard for Exynos 2600 (s5e9965), GKI kernel android16-6.12: GPU recovery guard.
 *
 * Intercepts amdgpu_device_gpu_recover via kprobe; BEFORE sgpu recovery runs:
 *   1) restores all 15 G3D fvmap points (offset 0x1354) to the stock values snapshotted at load;
 *   2) forces a firmware clock bounce via cal_dfs_set_rate(0x0B04000A, ...);
 *   3) invokes the original recovery routine with per-task passthrough and logs the live VDD_G3D0
 *      PMIC rail step from ESCA SRAM.
 */
#include <linux/module.h>
#include <linux/moduleparam.h>
#include <linux/kernel.h>
#include <linux/kprobes.h>
#include <linux/ptrace.h>
#include <linux/io.h>
#include <linux/sizes.h>
#include <linux/err.h>
#include <linux/delay.h>
#include <linux/atomic.h>
#include <linux/sched.h>
#include <linux/ktime.h>

extern void *get_fvmap_base(void);
extern void __iomem *get_esca_dump_addr(u32 layer);
extern u32 get_esca_secure_size(void);
extern int cal_dfs_set_rate(unsigned int id, unsigned long rate);
extern unsigned long cal_dfs_cached_get_rate(unsigned int id);

#define G3D_CAL		0x0B04000A
#define G3D_OFS		0x1354
#define TE_REG_OFS_AT	0x1BD8
#define TE_SRAM_MAX	0x80000
#define TE_MAPPED_MAX	0x40000
#define TE_SANE		48
#define TE_CEIL		208

static const u32 g3d_khz[] = {
	980000, 903000, 874000, 797000, 730000, 653000, 605000, 557000, 509000, 461000,
	408000, 356000, 298000, 226000, 180000,
};
#define G3D_NLV	ARRAY_SIZE(g3d_khz)

static int arm = 1;
module_param(arm, int, 0444);
static int fired;
module_param(fired, int, 0444);
static char status[200] = "carregando";
module_param_string(status, status, sizeof(status), 0444);

static void __iomem *pt;
static void __iomem *rail_g3d0;
static u32 orig[G3D_NLV];
static atomic_t inflight = ATOMIC_INIT(0);
static atomic_t fired_cnt = ATOMIC_INIT(0);
static atomic_t act_busy = ATOMIC_INIT(0);
#define TE_MAX_PASSTHRU 8
static struct task_struct *passthru_slots[TE_MAX_PASSTHRU];
static bool registered;

static int read_g3d0_step(void)
{
	return rail_g3d0 ? (int)readb(rail_g3d0 + 12) : -1;
}

static void te_act(const char *why, int seq)
{
	int i, restored = 0, r1 = 0, r2 = 0, wait = 0;
	unsigned long cur = 0, bounce = 0, target = 0;
	u64 t0 = ktime_get_ns(), t1;

	while (atomic_cmpxchg(&act_busy, 0, 1) != 0 && wait++ < 100)
		msleep(1);

	if (arm) {
		for (i = 0; i < G3D_NLV; i++) {
			if (readl(pt + i * 4) != orig[i]) {
				writel(orig[i], pt + i * 4);
				restored++;
			}
		}
		cur = cal_dfs_cached_get_rate(G3D_CAL);
		if (!cur) {
			bounce = orig[G3D_NLV - 1] & 0xffffff;
			target = orig[G3D_NLV - 2] & 0xffffff;
			r1 = cal_dfs_set_rate(G3D_CAL, bounce);
			r2 = cal_dfs_set_rate(G3D_CAL, target);
		} else {
			for (i = 0; i < G3D_NLV; i++) {
				unsigned long k = orig[i] & 0xffffff;

				if (k < cur) {
					bounce = k;
					break;
				}
			}
			if (!bounce)
				bounce = orig[G3D_NLV - 2] & 0xffffff;
			target = cur;
			r1 = cal_dfs_set_rate(G3D_CAL, bounce);
			r2 = cal_dfs_set_rate(G3D_CAL, target);
		}
	}
	t1 = ktime_get_ns();
	snprintf(status, sizeof(status), "%s #%d: restaurados=%d clock %lu->%lu->%lu ret=%d/%d trilho G3D0 %d em %llu us",
		 why, seq, restored, cur, bounce, target, r1, r2, read_g3d0_step(), (t1 - t0) / 1000);
	pr_info("te_gguard: %s\n", status);
	atomic_set_release(&act_busy, 0);
}

static int trigger_set(const char *val, const struct kernel_param *kp)
{
	if (!pt)
		return -ENODEV;
	te_act("manual", atomic_read(&fired_cnt));
	return 0;
}
static const struct kernel_param_ops trigger_ops = { .set = trigger_set };
module_param_cb(trigger, &trigger_ops, NULL, 0200);

typedef int (*recover_fn)(void *adev, void *job);
static struct kprobe kp = { .symbol_name = "amdgpu_device_gpu_recover" };

static int te_claim_passthru(void)
{
	int i;

	for (i = 0; i < TE_MAX_PASSTHRU; i++) {
		if (cmpxchg(&passthru_slots[i], NULL, current) == NULL)
			return i;
	}
	WRITE_ONCE(passthru_slots[0], current);
	smp_mb();
	return 0;
}

static int __nocfi te_wrap(void *adev, void *job)
{
	recover_fn f = (recover_fn)kp.addr;
	int r, cnt, slot;

	atomic_inc(&inflight);
	cnt = atomic_inc_return(&fired_cnt);
	WRITE_ONCE(fired, cnt);
	te_act("recuperacao", cnt);
	slot = te_claim_passthru();
	r = f(adev, job);
	smp_mb();
	WRITE_ONCE(passthru_slots[slot], NULL);
	pr_info("te_gguard: recuperacao terminou ret=%d, trilho G3D0 %d\n", r, read_g3d0_step());
	atomic_dec(&inflight);
	return r;
}

static int te_pre(struct kprobe *p, struct pt_regs *regs)
{
	int i;

	for (i = 0; i < TE_MAX_PASSTHRU; i++) {
		if (READ_ONCE(passthru_slots[i]) == current)
			return 0;
	}
	instruction_pointer_set(regs, (unsigned long)te_wrap);
	return 1;
}

static int __init te_gguard_init(void)
{
	void __iomem *fv = (void __iomem *)get_fvmap_base();
	void __iomem *esca;
	u32 sec, off;
	int i, ret;

	if (!fv) {
		snprintf(status, sizeof(status), "erro sem fvmap");
		pr_info("te_gguard: %s\n", status);
		return -ENODEV;
	}
	pt = fv + G3D_OFS;
	for (i = 0; i < G3D_NLV; i++) {
		orig[i] = readl(pt + i * 4);
		if ((orig[i] & 0xffffff) != g3d_khz[i] || (orig[i] >> 24) < TE_SANE || (orig[i] >> 24) > TE_CEIL) {
			snprintf(status, sizeof(status), "erro ponto %d: %u kHz %u uV", i,
				 orig[i] & 0xffffff, (orig[i] >> 24) * 6250);
			pr_info("te_gguard: %s\n", status);
			pt = NULL;
			return -EINVAL;
		}
	}
	esca = get_esca_dump_addr(0);
	if (!IS_ERR_OR_NULL(esca)) {
		sec = get_esca_secure_size();
		off = readl(fv + TE_REG_OFS_AT);
		if (off >= sec && !(off & 3) && off < TE_SRAM_MAX && (off - sec) + 164 <= TE_MAPPED_MAX)
			rail_g3d0 = esca + (off - sec);
	}
	kp.pre_handler = te_pre;
	ret = register_kprobe(&kp);
	if (ret) {
		snprintf(status, sizeof(status), "erro register_kprobe %d", ret);
		pr_info("te_gguard: %s\n", status);
		return ret;
	}
	registered = true;
	snprintf(status, sizeof(status), "armada (arm=%d): ponto0 %u kHz %u uV, trilho G3D0 %d", arm,
		 orig[0] & 0xffffff, (orig[0] >> 24) * 6250, read_g3d0_step());
	pr_info("te_gguard: %s, kprobe em %pS\n", status, kp.addr);
	return 0;
}

static void __exit te_gguard_exit(void)
{
	int n = 0;

	if (registered)
		unregister_kprobe(&kp);
	msleep(50);
	while ((atomic_read(&inflight) || atomic_read(&act_busy)) && n++ < 600)
		msleep(100);
	pr_info("te_gguard: removida (disparos=%d)\n", atomic_read(&fired_cnt));
}

module_init(te_gguard_init);
module_exit(te_gguard_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("Restaura a tensao de fabrica da GPU antes da recuperacao do driver");
