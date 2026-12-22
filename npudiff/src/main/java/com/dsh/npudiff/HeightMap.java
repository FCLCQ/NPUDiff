package com.dsh.npudiff;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.Properties;

/**
 * 高度图归一化参数：与训练端共用 assets/npudiff/heightmap.properties。
 *
 * 训练端见 npudiff-training/heightmap.py 的 forward()/inverse()，两边必须逐字对应。
 * 改动参数后必须重新训练模型，并重新安装模组 jar，否则高度会整体错位。
 *
 * transform:
 *   linear   : v = clip((h-base)/amp)        旧行为，base+amp 以上被压平成平台（白顶）
 *   tanh     : v = tanh((h-base)/amp)        无平台，但主体分辨率下降
 *   softknee : 主体保持线性（与旧行为同分辨率），尾部压缩但不为平台
 */
public final class HeightMap {
    private static final Properties P = load();

    public static final String TRANSFORM = P.getProperty("transform", "softknee").trim();
    public static final float BASE = f("base", 72f);
    public static final float AMP = f("amp", 25f);
    public static final float KNEE = f("knee", 1f);
    public static final float TAIL_SLOPE = f("tail_slope", 0.15f);
    public static final float CLIP = f("clip", 1f);
    public static final float OUT_CLIP = f("out_clip", 1.25f);
    public static final int SMOOTH_OUTPUT = (int) f("smooth_output", 0f);

    private HeightMap() {
    }

    private static Properties load() {
        Properties p = new Properties();
        try (InputStream in = HeightMap.class.getResourceAsStream("/assets/npudiff/heightmap.properties")) {
            if (in != null) {
                p.load(new InputStreamReader(in, "UTF-8"));
            }
        } catch (Throwable t) {
            // 读不到就用默认值；模组仍可启动，但会与训练端不一致。
        }
        return p;
    }

    private static float f(String key, float def) {
        try {
            return Float.parseFloat(P.getProperty(key, "").trim());
        } catch (Throwable t) {
            return def;
        }
    }

    /** 归一化 v -> 高度。与 heightmap.py 的 inverse() 必须完全一致。 */
    public static float toHeight(float v) {
        if ("tanh".equals(TRANSFORM)) {
            float c = Math.max(-0.999f, Math.min(0.999f, v));
            return BASE + AMP * atanh(c);
        }
        if ("softknee".equals(TRANSFORM)) {
            float av = Math.abs(v);
            float mag = av <= KNEE ? av : KNEE + (av - KNEE) / TAIL_SLOPE;
            return BASE + AMP * Math.copySign(mag, v);
        }
        // linear: 旧行为，模型输出再钳一次
        float c = Math.max(-OUT_CLIP, Math.min(OUT_CLIP, v));
        return BASE + AMP * c;
    }

    private static float atanh(float x) {
        return 0.5f * (float) Math.log((1f + x) / (1f - x));
    }

    /** 高度 -> 归一化 v。仅供诊断/测试使用，与 heightmap.py 的 forward() 对应。 */
    public static float toV(float h) {
        float x = (h - BASE) / AMP;
        if ("tanh".equals(TRANSFORM)) {
            return (float) Math.tanh(x);
        }
        if ("softknee".equals(TRANSFORM)) {
            float ax = Math.abs(x);
            float mag = ax <= KNEE ? ax : KNEE + TAIL_SLOPE * (ax - KNEE);
            return Math.copySign(mag, x);
        }
        return Math.max(-CLIP, Math.min(CLIP, x));
    }
}
