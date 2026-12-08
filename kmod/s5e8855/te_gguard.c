// SPDX-License-Identifier: GPL-2.0
/*
 * te_gguard for Exynos 1580 (s5e8855), GKI kernel android15-6.6: GPU recovery guard.
 *
 * Whenever the sgpu driver enters recovery (amdgpu_device_gpu_recover, called by job timeout and
 * hang detector), BEFORE recovery runs:
 *   1) restores the 10 G3D fvmap points to the stock values snapshotted at module load;
 *   2) forces a firmware clock bounce (cal_dfs_set_rate: step down one level and back), since
 *      fvmap changes only take effect on the next clock transition;
 *   3) invokes the original recovery routine.
 * Mechanism: kprobe on function entry; pre_handler redirects PC to te_wrap (normal process context,
 * allowed to sleep). te_wrap calls the original function with a per-task passthrough flag so the
 * kprobe lets it through. The function takes 2 arguments in this kernel's sgpu (adev, job), matching
 * Exynos 2600.
 *
 * The G3D table is verified identically to te_curve: header id and level count, bounds inside the
 * fvmap window, every frequency matching A566EXXUEDZJ1 ECT, and voltages between 300 mV and 1.3 V.
 * On mismatch, loading fails (reason logged to dmesg).
 * LOAD BEFORE applying any GPU undervolt (stock snapshot is captured at load time).
 * Parameters: arm=0 registers and logs only, without restoring or bouncing clocks.
 *             trigger (write-only): executes steps 1-2 immediately (testing without a hang).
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
#include <linux/stddef.h>

extern void *get_fvmap_base(void);
extern int cal_dfs_set_rate(unsigned int id, unsigned long rate);
extern unsigned long cal_dfs_cached_get_rate(unsigned int id);

#define G3D_CAL		0x0B04000D
#define G3D_IDX		13
#define HDR_SIZE	52
#define HDR_AREA	(23 * HDR_SIZE)	/* headers for all 23 ESCA domains */
#define TE_WINDOW	SZ_8K
#define TE_SANE		48	/* 300 mV: below this, the read entry is not a stock voltage */
#define TE_CEIL		208	/* 1.3 V */

/* Frequency (kHz) of each G3D level in the A566EXXUEDZJ1 firmware ECT, highest to lowest. */
static const u32 g3d_khz[] = {
	1408000, 1300000, 1152000, 1025000, 960000, 864000, 750000, 648000, 544000, 450000,
};
#define G3D_NLV	ARRAY_SIZE(g3d_khz)

static int arm = 1;
module_param(arm, int, 0444);
static int fired;
module_param(fired, int, 0444);
static char status[200] = "carregando";
module_param_string(status, status, sizeof(status), 0444);

static void __iomem *pt;
static u32 orig[G3D_NLV];
static atomic_t inflight = ATOMIC_INIT(0);
static struct task_struct *passthru;
static bool registered;

/* restores the table and forces a clock bounce; records the outcome in status */
static void te_act(const char *why)
{
	int i, restored = 0, r1 = 0, r2 = 0;
	unsigned long cur = 0, bounce = 0;
	u64 t0 = ktime_get_ns(), t1;

	if (arm) {
		for (i = 0; i < G3D_NLV; i++) {
			if (readl(pt + i * 4) != orig[i]) {
				writel(orig[i], pt + i * 4);
				restored++;
			}
		}
		cur = cal_dfs_cached_get_rate(G3D_CAL);
		/* neighbor level in the table: first below current; if already at lowest, the one above */
		for (i = 0; i < G3D_NLV; i++) {
			unsigned long k = orig[i] & 0xffffff;

			if (k < cur) {
				bounce = k;
				break;
			}
		}
		if (!bounce && G3D_NLV > 1)
			bounce = orig[G3D_NLV - 2] & 0xffffff;
		if (cur && bounce) {
			r1 = cal_dfs_set_rate(G3D_CAL, bounce);
			r2 = cal_dfs_set_rate(G3D_CAL, cur);
		}
	}
	t1 = ktime_get_ns();
	snprintf(status, sizeof(status), "%s #%d: restaurados=%d clock %lu->%lu->%lu ret=%d/%d em %llu us",
		 why, fired, restored, cur, bounce, cur, r1, r2, (t1 - t0) / 1000);
	pr_info("te_gguard: %s\n", status);
}

static int trigger_set(const char *val, const struct kernel_param *kp)
{
	if (!pt)
		return -ENODEV;
	te_act("manual");
	return 0;
}
static const struct kernel_param_ops trigger_ops = { .set = trigger_set };
module_param_cb(trigger, &trigger_ops, NULL, 0200);

typedef int (*recover_fn)(void *adev, void *job);
static struct kprobe kp = { .symbol_name = "amdgpu_device_gpu_recover" };

static int __nocfi te_wrap(void *adev, void *job)
{
	recover_fn f = (recover_fn)kp.addr;
	int r;

	atomic_inc(&inflight);
	fired++;
	te_act("recuperacao");
	WRITE_ONCE(passthru, current);
	r = f(adev, job);
	WRITE_ONCE(passthru, NULL);
	pr_info("te_gguard: recuperacao terminou ret=%d\n", r);
	atomic_dec(&inflight);
	return r;
}

static int te_pre(struct kprobe *p, struct pt_regs *regs)
{
	if (READ_ONCE(passthru) == current)
		return 0;		/* call from te_wrap: let the original function run */
	instruction_pointer_set(regs, (unsigned long)te_wrap);
	return 1;			/* skip original instruction: continue in te_wrap */
}

static int __init te_gguard_init(void)
{
	void __iomem *fv = (void __iomem *)get_fvmap_base();
	void __iomem *hdr;
	unsigned int id, lv, ov;
	int i, ret;

	if (!fv) {
		snprintf(status, sizeof(status), "erro sem fvmap");
		pr_info("te_gguard: %s\n", status);
		return -ENODEV;
	}
	hdr = fv + G3D_IDX * HDR_SIZE;
	id = readb(hdr);
	lv = readb(hdr + 1);
	ov = readw(hdr + 20);	/* o_ratevolt */
	if (id != G3D_IDX || lv != G3D_NLV || ov % 4 || ov < HDR_AREA || ov + G3D_NLV * 4 > TE_WINDOW) {
		snprintf(status, sizeof(status), "erro cabecalho G3D id=%u lv=%u ov=0x%x (esperado id=%d lv=%d)",
			 id, lv, ov, G3D_IDX, (int)G3D_NLV);
		pr_info("te_gguard: %s\n", status);
		return -ENODEV;
	}
	pt = fv + ov;
	for (i = 0; i < G3D_NLV; i++) {
		orig[i] = readl(pt + i * 4);
		if ((orig[i] & 0xffffff) != g3d_khz[i] || (orig[i] >> 24) < TE_SANE || (orig[i] >> 24) > TE_CEIL) {
			snprintf(status, sizeof(status), "erro ponto %d: %u kHz %u uV (esperado %u kHz)", i,
				 orig[i] & 0xffffff, (orig[i] >> 24) * 6250, g3d_khz[i]);
			pr_info("te_gguard: %s\n", status);
			pt = NULL;
			return -EINVAL;
		}
	}
	kp.pre_handler = te_pre;
	ret = register_kprobe(&kp);
	if (ret) {
		snprintf(status, sizeof(status), "erro register_kprobe %d", ret);
		pr_info("te_gguard: %s\n", status);
		return ret;
	}
	registered = true;
	snprintf(status, sizeof(status), "armada (arm=%d): ponto0 %u kHz %u uV", arm,
		 orig[0] & 0xffffff, (orig[0] >> 24) * 6250);
	pr_info("te_gguard: %s, kprobe em %pS\n", status, kp.addr);
	return 0;
}

static void __exit te_gguard_exit(void)
{
	int n = 0;

	if (registered)
		unregister_kprobe(&kp);
	msleep(50);
	while (atomic_read(&inflight) && n++ < 600)
		msleep(100);
	pr_info("te_gguard: removida (disparos=%d)\n", fired);
}

module_init(te_gguard_init);
module_exit(te_gguard_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("Restaura a tensao de fabrica da GPU antes da recuperacao do driver - Exynos 1580");
