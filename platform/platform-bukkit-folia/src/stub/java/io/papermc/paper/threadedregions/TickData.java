package io.papermc.paper.threadedregions;

/**
 * 编译期桩：镜像 Folia 的 TickData，仅供 Java 8 目标编译。
 *
 * <p>真身里 {@code TickReportData} / {@code SegmentedAverage} / {@code SegmentData} 都是
 * **record**（Java 16+），Java 8 编译器无法引用——因为它们的父类是 {@code java.lang.Record}。
 * 本桩把它们声明成普通类，只保留 record 自动生成的同名访问器，使 Java 8 目标编译得以通过。
 *
 * <p>**为什么运行期能对上**：Java 8 字节码里对这些方法的调用只记录「类名 + 方法名 + 描述符」，
 * 运行期由真类（record）按同样签名解析。record 的访问器是实例方法，与普通类方法在
 * invokevirtual 上完全等价。
 *
 * <p>**本类绝不打包进发行 jar**。
 */
public final class TickData {

    /** 单个 region 在某个时间窗的 tick 报告。 */
    public static final class TickReportData {

        /** 窗口内采集到的 tick 数。 */
        public int collectedTicks() {
            throw new UnsupportedOperationException("stub");
        }

        /** CPU 利用率（0..1）。 */
        public double utilisation() {
            throw new UnsupportedOperationException("stub");
        }

        /** TPS 分位段（ticks/秒）。 */
        public SegmentedAverage tpsData() {
            throw new UnsupportedOperationException("stub");
        }

        /** 每 tick 耗时分位段（纳秒）。 */
        public SegmentedAverage timePerTickData() {
            throw new UnsupportedOperationException("stub");
        }
    }

    /** 一组分位段。 */
    public static final class SegmentedAverage {

        public SegmentData segmentAll() {
            throw new UnsupportedOperationException("stub");
        }

        public SegmentData segment5PercentWorst() {
            throw new UnsupportedOperationException("stub");
        }

        public SegmentData segment1PercentWorst() {
            throw new UnsupportedOperationException("stub");
        }
    }

    /** 单个分位段的统计值。 */
    public static final class SegmentData {

        public double average() {
            throw new UnsupportedOperationException("stub");
        }
    }
}
