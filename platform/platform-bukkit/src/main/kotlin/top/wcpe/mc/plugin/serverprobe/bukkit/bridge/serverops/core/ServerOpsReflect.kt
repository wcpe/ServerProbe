package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core

import org.bukkit.Bukkit
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * 调用 Paper 扩展 API（`Server#setViewDistance` 等）的反射工具。
 *
 * 这些 API 不在跨版本 Bukkit 编译 classpath 中，且只有部分内核/版本存在，反射是必要例外。
 * 方法解析结果按目标类与方法签名缓存；调用失败仍会返回 null，由调用方按「不支持/未生效」回读确认。
 */
internal object ServerOpsReflect {

    private data class CallKey(
        val owner: Class<*>,
        val name: String,
        val argumentTypes: List<Class<*>>,
    )

    private data class SupportKey(val owner: Class<*>, val name: String, val arity: Int)

    private data class StaticKey(val owner: String, val name: String, val argumentTypes: List<Class<*>>)

    private val callMethods = ConcurrentHashMap<CallKey, Optional<Method>>()
    private val supportMethods = ConcurrentHashMap<SupportKey, Boolean>()
    private val staticMethods = ConcurrentHashMap<StaticKey, Optional<Method>>()

    /** 在服务器实例上按名字调用一个方法；不存在/失败返回 null。 */
    fun call(name: String, vararg args: Any?): Any? = callOn(Bukkit.getServer(), name, *args)

    /** 在任意对象上按名字调用一个方法（世界/玩家的 Paper 扩展 API 也走它）。 */
    fun callOn(target: Any, name: String, vararg args: Any?): Any? {
        val key = CallKey(target.javaClass, name, args.map { it?.javaClass ?: NullMarker::class.java })
        val method = runCatching {
            callMethods.computeIfAbsent(key) {
                Optional.ofNullable(findMethod(target.javaClass, name, args))
            }.orElse(null)
        }.getOrNull() ?: return null
        return invoke(method, target, name, args)
    }

    /** 可选诊断读取：目标存在但运行期拒绝该读取时按不可用返回 null；写动作仍走 [callOn] 的明确失败。 */
    fun optionalOn(target: Any, name: String, vararg args: Any?): Any? =
        runCatching { callOn(target, name, *args) }.getOrNull()

    /** 服务器是否声明了某个方法（只问能力，不调用）。 */
    fun supports(name: String, arity: Int): Boolean = supportsOn(Bukkit.getServer(), name, arity)

    /**
     * 调用一个**静态**方法（如 `TextComponent.fromLegacyText`）。
     *
     * 与 `callOn` 分开的理由：静态方法在类上、不在实例上，拿实例反射找不到。
     */
    fun callStatic(className: String, method: String, vararg args: Any?): Any? {
        val key = StaticKey(className, method, args.map { it?.javaClass ?: NullMarker::class.java })
        val found = runCatching {
            staticMethods.computeIfAbsent(key) {
                val target = runCatching { Class.forName(className) }.getOrNull()
                Optional.ofNullable(target?.methods?.firstOrNull { candidate ->
                    candidate.name == method && accepts(candidate.parameterTypes, args)
                })
            }.orElse(null)
        }.getOrNull() ?: return null
        return invoke(found, null, method, args)
    }

    /** 任意对象上是否声明了某个方法。 */
    fun supportsOn(target: Any, name: String, arity: Int): Boolean = runCatching {
        supportMethods.computeIfAbsent(SupportKey(target.javaClass, name, arity)) {
            target.javaClass.methods.any { it.name == name && it.parameterCount == arity }
        }
    }.getOrDefault(false)

    @Suppress("SpreadOperator") // Method.invoke 的 Kotlin 变参桥接只能展开，调用频率低且参数极少
    private fun invoke(method: Method, target: Any?, name: String, args: Array<out Any?>): Any? = try {
        method.invoke(target, *args) ?: true
    } catch (error: InvocationTargetException) {
        val cause = error.targetException
        throw ServerOpsFailure("COMMAND_FAILED", "调用 $name 失败：" + (cause.message ?: cause.javaClass.simpleName), error)
    } catch (error: IllegalAccessException) {
        throw ServerOpsFailure("UNSUPPORTED", "当前服务端不允许访问 $name", error)
    }

    private fun findMethod(owner: Class<*>, name: String, args: Array<out Any?>): Method? =
        owner.methods.firstOrNull { candidate ->
            candidate.name == name && accepts(candidate.parameterTypes, args)
        }

    private fun accepts(parameterTypes: Array<Class<*>>, args: Array<out Any?>): Boolean {
        if (parameterTypes.size != args.size) return false
        for (index in parameterTypes.indices) {
            val expected = parameterTypes[index]
            val argument = args[index]
            if (argument == null) {
                if (expected.isPrimitive) return false
                continue
            }
            if (!accepts(expected, argument.javaClass)) return false
        }
        return true
    }

    private fun accepts(expected: Class<*>, actual: Class<*>): Boolean {
        if (expected.isAssignableFrom(actual)) return true
        return when (expected) {
            java.lang.Integer.TYPE -> actual == java.lang.Integer::class.java
            java.lang.Long.TYPE -> actual == java.lang.Long::class.java
            java.lang.Double.TYPE -> actual == java.lang.Double::class.java
            java.lang.Float.TYPE -> actual == java.lang.Float::class.java
            java.lang.Boolean.TYPE -> actual == java.lang.Boolean::class.java
            java.lang.Byte.TYPE -> actual == java.lang.Byte::class.java
            java.lang.Short.TYPE -> actual == java.lang.Short::class.java
            java.lang.Character.TYPE -> actual == java.lang.Character::class.java
            else -> false
        }
    }

    /** null 实参的类型占位：只参与缓存键，不参与反射调用。 */
    private object NullMarker
}
