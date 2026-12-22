package com.dsh.npudiff;

// 高度归一化的跨语言对拍：Java 侧（生成端）与 Python 侧（训练端）必须给出同样的高度。
//
// 用法（需要 JDK）：
//   javac -d /tmp/hm -cp npudiff/src/main/resources \
//       npudiff/src/main/java/com/dsh/npudiff/HeightMap.java npudiff-training/HeightMapSelfTest.java
//   java -cp /tmp/hm:npudiff/src/main/resources com.dsh.npudiff.HeightMapSelfTest > /tmp/hm.txt
//   cd npudiff-training && python3 check_heightmap.py --java-out /tmp/hm.txt
//
// 输出格式: "v <v> <height>"，一行一个采样点。
public final class HeightMapSelfTest {
    public static void main(String[] args) {
        double[] vs = {-2.0, -1.6, -1.2, -1.0, -0.5, -0.1, 0.0, 0.1, 0.37,
                       0.9, 1.0, 1.05, 1.2, 1.6, 2.3, 2.5};
        for (double v : vs) {
            System.out.println(String.format("v %.6f %.6f", v, HeightMap.toHeight((float) v)));
        }
    }
}
