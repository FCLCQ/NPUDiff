package com.dsh.npud;

final class NativeDiffusion {
    static {
        System.loadLibrary("npud");
    }

    private NativeDiffusion() {
    }

    /** Creates the single QNN HTP session and warms it up. Returns "OK ..." or "ERR ...". */
    static native String init(String libDir, String modelPath);

    /** Runs flow-matching sampling for one 64x64 biome-conditioned heightmap. */
    static native float[] diffuse(long seed, int steps, float[] cond);
}
