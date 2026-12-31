package top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl

import io.papermc.paper.threadedregions.ThreadedRegionizer
import io.papermc.paper.threadedregions.TickRegions
import org.bukkit.World
import java.lang.reflect.AccessibleObject
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * Folia region 采集对 `net.minecraft` 侧的**运行时成员解析**（映射无关桥接）。
 *
 * ## 为什么需要这一层
 *
 * Folia 的 region 枚举本身只触碰 `io.papermc.paper.threadedregions` 补丁包（Folia 自有包，
 * 不参与 Mojang↔Spigot 映射变换，成员名跨映射一致），但「Bukkit 世界 → regionizer」与
 * 「region 中心区块 → 坐标」两处必须经过 `net.minecraft` 类型，而这些成员在不同映射系里
 * 名字不同：
 *
 * | 接触点 | Mojang 映射（1.20.5+ 官方运行时 / dev bundle） | Spigot 映射（1.20.x 生产 reobf） |
 * |---|---|---|
 * | 世界 → 内部世界 | `CraftWorld#getHandle() → ServerLevel` | 同左 → `WorldServer` |
 * | 内部世界 → regionizer | `regioniser`（Folia 补丁字段，两侧同名） | `regioniser` |
 * | 中心区块 | `ChunkPos`（1.20.1 字段 `x/z`；1.20.5+ record 访问器 `x()/z()`） | `ChunkCoordIntPair`（字段 `e/f`） |
 *
 * 若在编译期绑定其中任意一套名字，就会在另一种映射的运行时链接断裂（真机已实证：Mojang
 * 变体在 1.20.1 reobf 运行时加载即 `NoClassDefFoundError`；而 `getCenterChunk()` 返回类型
 * 的类名在两侧都不同，连共享基类都不能碰）。本层因此只经 `java.lang.reflect` 按**运行时
 * 实际类型**解析这 4 个接触点：不引用任何 `net.minecraft` 类名、不要求特定映射，同一份
 * 字节码覆盖所有映射（含未来新映射）。其余 region 统计、TickData 报告读取仍是编译期直编的
 * `threadedregions` 补丁类型。
 *
 * ## 解析顺序（优先已知映射名，未知映射走结构兜底）
 *
 * 1. 世界 → 内部世界句柄：CraftWorld 的无参 `getHandle()`（CraftBukkit 跨版本稳定方法）；
 * 2. 内部世界 → regionizer：先找 Folia 补丁字段名 `regioniser`，缺失时按字段类型
 *    `ThreadedRegionizer` 扫描兜底；
 * 3. [FoliaCenterChunks] 无法识别内核位图布局时，锁外通过无参 `getCenterChunk()` 读取中心；
 * 4. 中心区块 → 坐标：依次尝试 record 访问器 `x()/z()`、Bean 访问器 `getX()/getZ()`、
 *    字段 `x/z`、字段 `e/f`，都没有时退化为「实例 int 字段恰好两个」按声明顺序读取。
 *
 * ## 失败语义
 *
 * 解析失败抛 [FoliaRegionAccessError]（[LinkageError] 子类），由采样循环一次性告警并熔断，
 * 绝不静默降级为空数据——静默吞掉映射错配正是引入本层的历史原因。
 * 成员查找按运行时 Class 缓存（[ConcurrentHashMap]），命中后仅余反射调用本身的固定开销。
 */
internal object FoliaRegionBridge {

    /** Bukkit 世界类 → `getHandle()` 方法缓存。 */
    private val handleMethods = ConcurrentHashMap<Class<*>, Method>()

    /** 内部世界类 → `regioniser` 字段缓存。 */
    private val regioniserFields = ConcurrentHashMap<Class<*>, Field>()

    /** region 类 → `getCenterChunk()` 方法缓存。 */
    private val centerChunkMethods = ConcurrentHashMap<Class<*>, Method>()

    /**
     * 取 Bukkit 世界对应的内部世界句柄对象。
     *
     * 经 `CraftWorld#getHandle()` 反射调用：方法名跨 CraftBukkit 版本稳定，返回值类型随映射系
     * 不同（`ServerLevel`/`WorldServer`），本层只当 `Any` 处理，不触碰其类型名。
     */
    fun worldHandleOf(world: World): Any {
        val worldClass = world.javaClass
        val method = handleMethods.computeIfAbsent(worldClass) { clazz ->
            clazz.methods.firstOrNull {
                it.name == "getHandle" && it.parameterCount == 0 && !Modifier.isStatic(it.modifiers)
            }?.also { open(it) }
                ?: accessFailure(
                    "Bukkit 世界类 ${clazz.name} 缺少无参 getHandle()，无法取得内部世界句柄（映射/服务端实现不兼容）",
                )
        }
        val handle = try {
            method.invoke(world)
        } catch (error: InvocationTargetException) {
            throw propagate(error, "调用 ${worldClass.name}#getHandle() 失败")
        } catch (error: ReflectiveOperationException) {
            accessFailure("调用 ${worldClass.name}#getHandle() 失败：${error.message}", error)
        }
        return handle
            ?: accessFailure("${worldClass.name}#getHandle() 返回 null，无法取得内部世界句柄")
    }

    /**
     * 取世界对应的 regionizer。
     *
     * `regioniser` 是 Folia 补丁字段，实测 Mojang/Spigot 两套映射同名；仍保留按字段类型
     * `ThreadedRegionizer` 的兜底扫描，适配未来可能发生的改名字段。
     */
    @Suppress("UNCHECKED_CAST")
    fun regioniserOf(world: World): ThreadedRegionizer<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> {
        val handle = worldHandleOf(world)
        val handleClass = handle.javaClass
        val field = regioniserFields.computeIfAbsent(handleClass) { clazz ->
            findRegioniserField(clazz).also { open(it) }
        }
        val value = try {
            field.get(handle)
        } catch (error: IllegalAccessException) {
            accessFailure("读取 ${handleClass.name}#${field.name} 失败：${error.message}", error)
        } ?: accessFailure("${handleClass.name}#${field.name} 为 null，无法枚举 Folia region")
        return value as? ThreadedRegionizer<TickRegions.TickRegionData, TickRegions.TickRegionSectionData>
            ?: accessFailure(
                "${handleClass.name}#${field.name} 不是 ThreadedRegionizer（实际 ${value.javaClass.name}）",
            )
    }

    /**
     * 兼容未知位图布局，取 region 中心区块坐标（x, z）；region 被销毁 / 无 owned chunks 时返回 null。
     *
     * `ThreadedRegion#getCenterChunk()` 的返回类型在 Mojang 映射是 `ChunkPos`、在 Spigot
     * 映射是 `ChunkCoordIntPair`——连类名都不同，故方法必须反射调用（不能把返回类型写进
     * 本层字节码）；坐标读取交给 [FoliaChunkPositions] 按运行时形状解析。
     */
    fun centerChunkOf(
        region: ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData>,
    ): Pair<Int, Int>? {
        val regionClass = region.javaClass
        val method = centerChunkMethods.computeIfAbsent(regionClass) { clazz ->
            findNoArgMethod(clazz, "getCenterChunk")?.also { open(it) }
                ?: throw FoliaRegionAccessError("region 类 ${clazz.name} 缺少无参 getCenterChunk()，无法读取中心区块")
        }
        val chunk = try {
            method.invoke(region)
        } catch (error: InvocationTargetException) {
            return centerChunkInvocationFailure(error)
        } catch (error: ReflectiveOperationException) {
            accessFailure("调用 ${regionClass.name}#getCenterChunk() 失败：${error.message}", error)
        } ?: return null
        return FoliaChunkPositions.coordinatesOf(chunk)
    }

    /** 先按 Folia 补丁字段名 `regioniser` 找，再按 `ThreadedRegionizer` 字段类型兜底。 */
    private fun findRegioniserField(clazz: Class<*>): Field {
        findFieldByName(clazz, "regioniser")?.let { return it }
        for (current in hierarchy(clazz)) {
            for (field in current.declaredFields) {
                if (!Modifier.isStatic(field.modifiers) && ThreadedRegionizer::class.java.isAssignableFrom(field.type)) {
                    return field
                }
            }
        }
        return accessFailure(
            "内部世界类 ${clazz.name} 缺少 regioniser 字段（既无同名成员，也无 ThreadedRegionizer 类型字段）",
        )
    }

    private fun findFieldByName(clazz: Class<*>, name: String): Field? {
        for (current in hierarchy(clazz)) {
            current.declaredFields.firstOrNull {
                it.name == name && !Modifier.isStatic(it.modifiers)
            }?.let { return it }
        }
        return null
    }

    private fun findNoArgMethod(clazz: Class<*>, name: String): Method? {
        for (current in hierarchy(clazz)) {
            current.declaredMethods.firstOrNull {
                it.name == name && it.parameterCount == 0 && !Modifier.isStatic(it.modifiers)
            }?.let { return it }
        }
        // 兜底查公开继承方法（declared 扫不到时）
        return clazz.methods.firstOrNull {
            it.name == name && it.parameterCount == 0 && !Modifier.isStatic(it.modifiers)
        }
    }

    /** 尝试放开访问（record 私有字段 / 包内类成员需要）；失败时交由后续访问报错并熔断。 */
    private fun open(member: AccessibleObject) {
        member.trySetAccessible()
    }

    /** 中心区块读取的瞬态异常只允许普通异常降级，所有 Error 都必须熔断传播。 */
    private fun centerChunkInvocationFailure(error: InvocationTargetException): Pair<Int, Int>? {
        val target = error.targetException
        if (target is Error) {
            throw target
        }
        return null
    }

    /** 把反射调用目标异常拆包；链路错误与运行时异常保持原样，其余统一包装。 */
    private fun propagate(error: InvocationTargetException, message: String): Nothing {
        val target = error.targetException
        val propagated = when {
            target is Error -> target
            target is RuntimeException -> target
            else -> FoliaRegionAccessError(
                "$message：${target.javaClass.simpleName}: ${target.message}",
                target,
            )
        }
        throw propagated
    }

    /** 统一创建可熔断的成员访问错误，避免在各入口重复抛出语句。 */
    private fun accessFailure(message: String, cause: Throwable? = null): Nothing =
        throw FoliaRegionAccessError(message, cause)

    private fun hierarchy(clazz: Class<*>): Sequence<Class<*>> =
        generateSequence(clazz) { it.superclass }.takeWhile { it != Any::class.java }
}

/**
 * 中心区块对象的坐标提取（映射无关）。
 *
 * 不同映射系下该对象的类名、字段名、访问器形态都不同（见 [FoliaRegionBridge] 的表格），
 * 这里按运行时实际 Class 解析并缓存读取器：[x] / [z] 访问器（record 风格的 `x()/z()`）→
 * `getX()/getZ()` → 字段 `x/z` → 字段 `e/f` → 恰好两个实例 int 字段的顺序兜底。
 */
internal object FoliaChunkPositions {

    /** 区块坐标类 → 读取器缓存。 */
    private val readers = ConcurrentHashMap<Class<*>, CoordReader>()

    /** 读取该区块对象对应的中心区块坐标 (x, z)。 */
    fun coordinatesOf(chunk: Any): Pair<Int, Int> = readerFor(chunk.javaClass).read(chunk)

    /** 取（或解析并缓存）指定区块类的坐标读取器；无法解析时抛 [FoliaRegionAccessError]。 */
    fun readerFor(clazz: Class<*>): CoordReader = readers.computeIfAbsent(clazz) { resolve(it) }

    /** 区块坐标读取器（字段或方法两种形态）。 */
    internal interface CoordReader {
        /** 从区块对象读出 (x, z)。 */
        fun read(chunk: Any): Pair<Int, Int>
    }

    /** 经字段读取坐标。 */
    internal class FieldReader(private val xField: Field, private val zField: Field) : CoordReader {
        override fun read(chunk: Any): Pair<Int, Int> = try {
            xField.getInt(chunk) to zField.getInt(chunk)
        } catch (error: IllegalAccessException) {
            throw FoliaRegionAccessError("读取区块坐标字段失败：${error.message}", error)
        }
    }

    /** 经无参方法读取坐标。 */
    internal class MethodReader(private val xMethod: Method, private val zMethod: Method) : CoordReader {
        override fun read(chunk: Any): Pair<Int, Int> = invokeInt(xMethod, chunk) to invokeInt(zMethod, chunk)

        private fun invokeInt(method: Method, chunk: Any): Int = try {
            method.invoke(chunk) as Int
        } catch (error: ReflectiveOperationException) {
            throw FoliaRegionAccessError(
                "调用 ${method.declaringClass.name}#${method.name}() 读取区块坐标失败：${error.message}",
                error,
            )
        }
    }

    /** 解析指定类的坐标读取器（优先已知映射命名，未知映射走结构兜底）。 */
    private fun resolve(clazz: Class<*>): CoordReader {
        pairOfIntMethods(clazz, "x", "z")?.let { (x, z) -> return MethodReader(x, z) }
        pairOfIntMethods(clazz, "getX", "getZ")?.let { (x, z) -> return MethodReader(x, z) }
        pairOfIntFields(clazz, "x", "z")?.let { (x, z) -> return FieldReader(x, z) }
        pairOfIntFields(clazz, "e", "f")?.let { (e, f) -> return FieldReader(e, f) }
        // 结构兜底：实例 int 字段恰好两个时按声明顺序取 (x, z)。
        // 已验证覆盖：Mojang 1.20.1 ChunkPos（字段 x/z）、Spigot 1.20.1 ChunkCoordIntPair（字段 e/f）、
        // 以及未来把 record 访问器改名到其他混淆名的映射（record 组件字段仍按 x、z 顺序声明）。
        val intFields = instanceIntFields(clazz)
        if (intFields.size == 2) {
            return FieldReader(intFields[0], intFields[1])
        }
        throw FoliaRegionAccessError(
            "中心区块坐标无法解析：${clazz.name} 既无 x/z、e/f、x()/z()、getX()/getZ() 成员，" +
                "也不存在恰好两个 int 实例字段（实际 ${intFields.size} 个）",
        )
    }

    /** 查找两个无参实例 int 方法（record 访问器 / Bean getter），返回前先尝试放开访问。 */
    private fun pairOfIntMethods(clazz: Class<*>, xName: String, zName: String): Pair<Method, Method>? {
        val x = noArgIntMethod(clazz, xName) ?: return null
        val z = noArgIntMethod(clazz, zName) ?: return null
        return x to z
    }

    private fun noArgIntMethod(clazz: Class<*>, name: String): Method? {
        val method = clazz.methods.firstOrNull {
            it.name == name && it.parameterCount == 0 && !Modifier.isStatic(it.modifiers) &&
                it.returnType == Int::class.javaPrimitiveType
        } ?: return null
        method.trySetAccessible()
        return method
    }

    /** 查找两个实例 int 字段（按指定名字），返回前先尝试放开访问。 */
    private fun pairOfIntFields(clazz: Class<*>, xName: String, zName: String): Pair<Field, Field>? {
        val x = namedIntField(clazz, xName) ?: return null
        val z = namedIntField(clazz, zName) ?: return null
        return x to z
    }

    private fun namedIntField(clazz: Class<*>, name: String): Field? {
        for (current in hierarchy(clazz)) {
            current.declaredFields.firstOrNull {
                it.name == name && !Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType
            }?.let { field ->
                field.trySetAccessible()
                return field
            }
        }
        return null
    }

    private fun instanceIntFields(clazz: Class<*>): List<Field> {
        val result = ArrayList<Field>()
        for (current in hierarchy(clazz)) {
            for (field in current.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.isSynthetic) {
                    continue
                }
                if (field.type == Int::class.javaPrimitiveType) {
                    field.trySetAccessible()
                    result.add(field)
                }
            }
        }
        return result
    }

    private fun hierarchy(clazz: Class<*>): Sequence<Class<*>> =
        generateSequence(clazz) { it.superclass }.takeWhile { it != Any::class.java }
}

/**
 * Folia 内部映射成员反射解析失败（成员缺失/形态漂移/映射不兼容）。
 *
 * 继承 [LinkageError]：对采样循环而言这属于「运行期环境导致的链路不可用」，会触发一次性
 * 熔断告警而不是每秒重试刷屏，也不会被静默吞成空数据。
 */
internal class FoliaRegionAccessError(message: String, cause: Throwable? = null) : LinkageError(message, cause)
