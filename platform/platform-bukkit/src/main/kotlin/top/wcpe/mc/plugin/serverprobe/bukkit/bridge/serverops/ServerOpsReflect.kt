package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops

import org.bukkit.Bukkit

/**
 * 调用 Paper 扩展 API（`Server#setViewDistance` 等）的反射工具。
 *
 * ## 为什么不用直接调用
 *
 * 探针要在 Bukkit 1.8–1.21 与各种分支（Paper/Purpur/Folia）上都能加载。这些方法
 * 在非 Paper 服务端根本不存在，直接写方法调用会在类链接阶段就失败（`NoSuchMethodError`
 * 在调用点才抛，但那已经是运行期了）。反射 + 失败返回 null 是“能做就做、不能做就说不可用”。
 *
 * ## 返回值语义
 *
 * `null` = 方法不存在或调用抛错（调用方按 `UNSUPPORTED` 上报）；
 * 否则返回方法返回值（void 方法包装成 true）。
 */
internal object ServerOpsReflect {

    /** 在服务器实例上按名字调用一个方法；不存在/失败返回 null。 */
    fun call(name: String, vararg args: Any?): Any? = callOn(Bukkit.getServer(), name, *args)

    /** 在任意对象上按名字调用一个方法（世界/玩家的 Paper 扩展 API 也走它）。 */
    fun callOn(target: Any, name: String, vararg args: Any?): Any? = runCatching {
        val method = target.javaClass.methods.firstOrNull { candidate ->
            candidate.name == name && accepts(candidate.parameterTypes, args)
        } ?: return null
        val result = method.invoke(target, *args)
        result ?: true
    }.getOrNull()

    /** 服务器是否声明了某个方法（只问能力，不调用）。 */
    fun supports(name: String, arity: Int): Boolean = runCatching {
        Bukkit.getServer().javaClass.methods.any { it.name == name && it.parameterCount == arity }
    }.getOrDefault(false)

    /**
     * 调用一个**静态**方法（如 `TextComponent.fromLegacyText`）。
     *
     * 与 `callOn` 分开的理由：静态方法在类上、不在实例上，拿实例反射找不到。
     */
    fun callStatic(className: String, method: String, vararg args: Any?): Any? = runCatching {
        val target = Class.forName(className)
        val found = target.methods.firstOrNull { candidate ->
            candidate.name == method && candidate.parameterCount == args.size
        } ?: return null
        found.invoke(null, *args) ?: true
    }.getOrNull()

    /**
     * 任意对象上是否声明了某个方法。
     *
     * 存在理由：Paper 的扩展方法（如 `World#setViewDistance`）在编译期 classpath 里
     * 可能根本没有，直接调用会编译不过；而设置列表需要提前告诉前端「这一项能不能改」，
     * 否则用户点了才报错。
     */
    fun supportsOn(target: Any, name: String, arity: Int): Boolean = runCatching {
        target.javaClass.methods.any { it.name == name && it.parameterCount == arity }
    }.getOrDefault(false)

    private fun accepts(parameterTypes: Array<Class<*>>, args: Array<out Any?>): Boolean {
        if (parameterTypes.size != args.size) return false
        for (index in parameterTypes.indices) {
            val expected = parameterTypes[index]
            val actual = args[index] ?: return !expected.isPrimitive
            if (!accepts(expected, actual.javaClass)) return false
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
}
