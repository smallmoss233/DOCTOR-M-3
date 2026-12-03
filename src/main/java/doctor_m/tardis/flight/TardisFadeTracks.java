package doctor_m.tardis.flight;

/**
 * 外壳淡入/淡出的脉冲轨道 —— 数据来自新版参考动画（Bedrock 动画 JSON，
 * 逐关键帧线性插值）。
 *
 * <p>DEMAT：27.5t 保持全实体（留给关门动画）→ 五次递进脉冲（下探更深、
 * 回升更浅）→ 185t 归零。MAT：前 215t 完全不可见（MAT 前半段外壳不出现，
 * 设定如此）→ 镜像脉冲递进 → 388t 实体化。正常降落与坠机共用同一轨道、
 * 同一速度（坠机的急促感由音效 pitch 承担，不由动画压缩承担）。
 *
 * <p>关键帧 {tick, alpha}，tick 为轨道内经过 tick（×20 由秒换算），升序排列。
 */
public final class TardisFadeTracks {

    private TardisFadeTracks() {}

    private static final float[][] DEMAT = {
            {0f,      1.00f},
            {27.5f,   1.00f},  // 1.375s 全实体保持
            {50f,     0.75f},  // 2.5s 第一次下探
            {65f,     0.90f},  // 3.25s 回升（脉冲）
            {85f,     0.55f},
            {100f,    0.75f},
            {120f,    0.35f},
            {133.3f,  0.50f},
            {160f,    0.15f},
            {170f,    0.15f},
            {185f,    0.00f},  // 9.25s 完全消失
    };

    private static final float[][] MAT = {
            {0f,      0.00f},
            {215f,    0.00f},  // 10.75s 隐身段
            {231.7f,  0.25f},
            {250f,    0.10f},
            {260f,    0.10f},
            {275f,    0.45f},
            {285f,    0.30f},
            {290f,    0.30f},
            {310f,    0.65f},
            {325f,    0.40f},
            {330.8f,  0.40f},
            {348.3f,  0.75f},
            {360f,    0.75f},
            {388.3f,  1.00f},  // 19.4167s 完全实体化
    };

    /** DEMAT 轨道达到 alpha=0 的时刻；起飞中 removeExterior 以此为触发点。 */
    public static final int DEMAT_DURATION_TICKS = 185;
    /** MAT 轨道达到 alpha=1 的时刻（早于 400t 的 LANDING 结束）。 */
    public static final int MAT_DURATION_TICKS = 389;

    /** 起飞淡出：startFadeOut 后的经过 tick → alpha。 */
    public static float dematAlpha(float elapsedTicks) {
        return alphaAt(DEMAT, elapsedTicks);
    }

    /** 降落淡入：placeExterior 后的经过 tick → alpha（正常降落与坠机同轨同速）。 */
    public static float matAlpha(float elapsedTicks) {
        return alphaAt(MAT, elapsedTicks);
    }

    /** 逐关键帧线性插值，两端 clamp。 */
    private static float alphaAt(float[][] track, float t) {
        int n = track.length;
        if (t <= track[0][0]) return track[0][1];
        if (t >= track[n - 1][0]) return track[n - 1][1];
        int lo = 0;
        while (lo + 1 < n && track[lo + 1][0] <= t) lo++;
        float[] a = track[lo];
        float[] b = track[lo + 1];
        float f = (t - a[0]) / (b[0] - a[0]);
        return a[1] + (b[1] - a[1]) * f;
    }
}