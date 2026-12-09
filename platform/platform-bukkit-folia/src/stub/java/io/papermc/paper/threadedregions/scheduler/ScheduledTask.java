package io.papermc.paper.threadedregions.scheduler;

import org.bukkit.plugin.Plugin;

/**
 * 编译期桩：镜像 Folia 的 {@code ScheduledTask}（公开 API，位于 folia-api）。
 *
 * <p><b>为什么必须有这个桩</b>：{@link RegionScheduler#run} 的返回类型正是本类型。
 * 返回类型不参与泛型擦除，会原样进入字节码描述符——若这里缺失、或写成 {@code Object}，
 * 编译出的调用点描述符就是 {@code run(...)Ljava/lang/Object;}，
 * 而运行时 Folia 真方法的描述符是 {@code run(...)LScheduledTask;}，
 * JVM 按「类名 + 方法名 + 精确描述符」解析，必然抛 {@code NoSuchMethodError}。
 *
 * <p><b>为什么可以只镜像这么少的方法</b>：本模块对 {@code run} 的返回值只做丢弃处理
 * （{@code scheduler.run(plugin, location) { task.run() }}），从不调用返回值的成员。
 * 桩只需提供「同名同签名」的类型占位，方法体不会被链接。
 * 一旦将来有人真要消费返回值，必须把对应方法补齐，否则运行期才会炸。
 *
 * <p>**不打包进发行 jar**。
 */
public interface ScheduledTask {

    /** 提交该任务的插件。 */
    Plugin getOwningPlugin();

    /** 是否为周期性任务。 */
    boolean isRepeatingTask();

    /** 取消该任务。 */
    CancelledState cancel();

    /** 当前执行状态。 */
    ExecutionState getExecutionState();

    /** 是否已取消。 */
    default boolean isCancelled() {
        return this.getExecutionState() == ExecutionState.CANCELLED;
    }

    /** 取消结果。取值与 Folia 真枚举一致（本桩不参与运行期运算）。 */
    enum CancelledState {
        CANCELLED_BY_CALLER,
        CANCELLED_ALREADY,
        RUNNING,
        ALREADY_EXECUTED
    }

    /** 执行状态。取值与 Folia 真枚举一致（本桩不参与运行期运算）。 */
    enum ExecutionState {
        IDLE,
        RUNNING,
        CANCELLED,
        FINISHED
    }
}
