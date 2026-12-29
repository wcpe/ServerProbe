package top.wcpe.mc.plugin.serverprobe.core.jmx

import java.lang.management.ManagementFactory

/**
 * JMX CPU 指标读取支持。
 *
 * 进程/系统 CPU 占用率并非 JDK 标准 [java.lang.management.OperatingSystemMXBean] 的能力,
 * 而是其平台扩展接口 `com.sun.management.OperatingSystemMXBean`提供的:
 * - `getProcessCpuLoad()`:当前 JVM 进程 CPU 占用率;
 * - `getSystemCpuLoad()`:系统整体 CPU 占用率(JDK 14+ 标记为 `@Deprecated`但仍存在可用,
 *   并新增同义的 `getCpuLoad`作为推荐替代)。
 *
 * `com.sun.management` 属于 JDK 平台自带的 jdk.management 模块,编译期直接可见,
 * 此前一律反射调用属编译期可见 API 的误用,且每次调用重新 `getMethod` 无缓存。
 * 现改为 `instanceof` 静态判定后直接调用:不实现扩展接口的运行时(如纯 JRE 裁剪镜像)
 * 自然落进"不可用"分支,语义与原先的失败回退一致。
 *
 * 约定:**返回 -1.0 表示当前 JDK 不提供该指标**;其余返回值落在 0.0–1.0 区间(占用率)。
 *
 * 本类为无副作用、无状态的纯读取工具,以 `object`实现且不纳入 IOC 容器。
 */
object JmxSupport {

    /** 表示"当前 JDK 不提供该指标"的哨兵值。 */
    private const val UNAVAILABLE = -1.0

    /** 操作系统 MXBean 实例;主流 JDK 上它实现 `com.sun.management.OperatingSystemMXBean`。 */
    private val osBean = ManagementFactory.getOperatingSystemMXBean()

    /** 进程所有线程累计消耗的 CPU 纳秒。该计数不受容器 CPU 配额分母影响。 */
    fun processCpuTimeNanos(): Long? {
        val bean = osBean as? com.sun.management.OperatingSystemMXBean ?: return null
        return runCatching { bean.processCpuTime }.getOrNull()?.takeIf { it >= 0 }
    }

    /**
     * 读取当前 JVM 进程的 CPU 占用率。
     *
     * @return 进程 CPU 占用率(0.0–1.0);当前 JDK 不提供时为 -1.0。
     */
    fun processCpuLoad(): Double {
        val bean = osBean as? com.sun.management.OperatingSystemMXBean ?: return UNAVAILABLE
        return runCatching { bean.processCpuLoad }.getOrDefault(UNAVAILABLE)
    }

    /**
     * 读取系统整体的 CPU 占用率。
     *
     * 直接调用 `getSystemCpuLoad`——该方法自 JDK 5 起存在于全部主流 JDK,JDK 14+ 虽标记
     * `@Deprecated` 但并未移除且正常返回有效值。JDK 14+ 的同义新方法 `getCpuLoad` 在
     * Java 8 编译 classpath 上不可见,而旧方法全版本可用,故不做反射回退:
     * 旧方法返回 -1.0 即按「当前 JDK 不提供该指标」语义上报,不再尝试其他途径。
     *
     * @return 系统 CPU 占用率(0.0–1.0);当前 JDK 不提供时为 -1.0。
     */
    @Suppress("DEPRECATION")
    fun systemCpuLoad(): Double {
        val bean = osBean as? com.sun.management.OperatingSystemMXBean ?: return UNAVAILABLE
        return runCatching { bean.systemCpuLoad }.getOrDefault(UNAVAILABLE)
    }
}
