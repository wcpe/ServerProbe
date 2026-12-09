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
     * 优先调用 `getSystemCpuLoad`——该方法自 JDK 14+ 虽被标记 `@Deprecated`,但仍存在且可正常返回有效值,
     * 因此实际首选它即可拿到结果;仅当它确实不可用(异常或负值语义外的失败)时,才回退到 JDK 14+ 新增的
     * 同义方法 `getCpuLoad`(下方回退分支在主流 JDK 上几乎为死代码,仅作极端环境的防御)。
     *
     * @return 系统 CPU 占用率(0.0–1.0);当前 JDK 不提供时为 -1.0。
     */
    @Suppress("DEPRECATION")
    fun systemCpuLoad(): Double {
        val bean = osBean as? com.sun.management.OperatingSystemMXBean ?: return UNAVAILABLE
        val legacy = runCatching { bean.systemCpuLoad }.getOrDefault(UNAVAILABLE)
        if (legacy != UNAVAILABLE) {
            return legacy
        }
        // 旧名确实不可用时才走到这里,回退 JDK 14+ 的新名作极端防御。
        // `getCpuLoad` 在 Java 8 编译 classpath 上不存在,只能用反射——属编译期不可见的合法例外;
        // Method 对象进程内不可变,解析一次缓存,且仅在极端路径上才会用到。
        val method = cpuLoadMethod ?: return UNAVAILABLE
        return runCatching { (method.invoke(bean) as? Double) ?: UNAVAILABLE }.getOrDefault(UNAVAILABLE)
    }

    /** JDK 14+ 新增的 `getCpuLoad` 方法缓存;老 JDK/缺失时为 null,属预期降级。 */
    private val cpuLoadMethod: java.lang.reflect.Method? = runCatching {
        com.sun.management.OperatingSystemMXBean::class.java.getMethod("getCpuLoad")
    }.getOrNull()
}
