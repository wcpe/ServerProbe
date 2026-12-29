package top.wcpe.mc.plugin.serverprobe.core.cpu

import top.wcpe.taboolib.ioc.annotation.Service
import java.io.File
import java.net.URL
import java.net.URLClassLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.jar.JarFile

/**
 * 插件 ClassLoader 注册表。
 *
 * 平台层(platform-bukkit)在初始化时把各插件的 ClassLoader 注册进来,
 * 供 [CpuAttributionSampler] 把线程栈帧归并到具体插件:对某栈帧的类名,判定它归属于哪个插件。
 * 归属以**定义加载器**为准——只验"能加载"会把经父委派可见的 JDK/服务端类全归给迭代顺序靠前的
 * 插件(见 Issue #13)。
 *
 * 判定方式:**注册时一次性枚举各插件 ClassLoader 的 classpath(jar / 目录)建类名索引**,[ownerOf]
 * 退化为纯查表。旧实现对每个未命中的类名遍历全部插件 ClassLoader 调 `loadClass` 探测——失败要
 * 构造 ClassNotFoundException(填栈 trace)并逐个扫描 jar;采样每轮 ≈1 秒 × 260 线程 × 40 帧,
 * 不断冒出的新类名会把异步采样线程烧到 ~100% CPU(真机火焰图大半是 ZipFile.getEntry 与
 * ClassNotFoundException.fillInStackTrace)。现索引命中即归属,未命中即确定无归属,不做类加载。
 * 无法枚举 classpath 的非 [URLClassLoader] 加载器仍保留旧的 `loadClass` 探测路径(并负缓存结果)。
 *
 * 作为 IOC [Service],平台无关,落位于 core。
 */
@Service
class PluginClassLoaderRegistry {

    /** 插件名 → ClassLoader(读多写少,插件装载期注册)。 */
    private val loaders = ConcurrentHashMap<String, ClassLoader>()

    /** 类名 → 插件名 解析缓存;空串占位表示"已确认无插件归属"(避免反复遍历 CL)。 */
    private val classOwner = ConcurrentHashMap<String, String>()

    /** 类名 → 插件名 静态索引(由各插件 ClassLoader 的 classpath 枚举而来,注册时增量构建)。 */
    private val classIndex = ConcurrentHashMap<String, String>()

    /**
     * 注册一个插件 ClassLoader,并枚举其 classpath 记入类名索引。
     *
     * @param name 插件名。
     * @param loader 该插件的 ClassLoader。
     */
    fun register(name: String, loader: ClassLoader) {
        loaders[name] = loader
        // 新注册的插件可能带来此前被判"无归属"的类(负缓存),整体失效重查
        classOwner.clear()
        indexClasspath(name, loader)
    }

    /** 按插件名取 ClassLoader。
     *
     * 这里是「插件名 → 加载器」的**正向 O(1) 查表**，与 [ownerOf] 的「类名 → 所属插件」
     * 反查是两回事：反查需要遍历全部 CL 并试加载，正向只需一次 map 查找。
     * 插件元数据（如 loaderSummary）**必须**走这个入口——
     * 曾误把插件名当类名丢给 ownerOf，导致每个插件都做一轮全量 CL 遍历 + 无效类加载，
     * 60+ 插件时直接拖过 MCP 同步调用超时。
     *
     * @param name 插件名。
     * @return 该插件的 ClassLoader；未注册时为 null。
     */
    fun loaderOf(name: String): ClassLoader? = loaders[name]

    /** 采样前检查是否有可归因的插件，避免复制插件名集合。 */
    fun isEmpty(): Boolean = loaders.isEmpty()

    /**
     * 注销一个插件(插件禁用/卸载时调用),同时清空其相关的类归属缓存与类名索引。
     *
     * @param name 插件名。
     */
    fun unregister(name: String) {
        loaders.remove(name)
        // 该插件贡献的类名索引一并移除,并清空解析缓存(下次按剩余索引重查)
        classIndex.entries.removeAll { it.value == name }
        classOwner.clear()
    }

    /**
     * 解析某类名归属的插件名。
     *
     * 先查解析缓存;未命中查注册时建立的 classpath 类名索引(纯查表,**不触发类加载**)。
     * 仅当存在无法枚举 classpath 的加载器(非 [URLClassLoader])时才回退 `loadClass` 探测,
     * 并要求该类由该加载器(或其子加载器)定义(不初始化类,避免触发静态块);
     * 全部 miss 记"无归属"占位缓存后返回 null。
     *
     * @param className 全限定类名。
     * @return 归属插件名;无任何插件定义该类时为 null。
     */
    fun ownerOf(className: String): String? {
        classOwner[className]?.let { return it.takeIf(String::isNotEmpty) }
        classIndex[className]?.let {
            classOwner[className] = it
            return it
        }
        // 仅无法枚举 classpath 的加载器保留 loadClass 探测;URLClassLoader 的类已全部入索引,
        // 查不到即确认为无归属,不再触发类加载/异常
        for ((name, loader) in loaders) {
            if (loader is URLClassLoader) continue
            if (tryLoad(loader, className)) {
                classOwner[className] = name
                return name
            }
        }
        // 记"无归属"占位(空串),避免对相同类名反复遍历 CL
        classOwner[className] = ""
        return null
    }

    /**
     * 枚举一个插件 ClassLoader 的 classpath 并登记"类名 → 插件名"索引。
     *
     * 仅处理 [URLClassLoader](Bukkit/Paper 的插件 ClassLoader 均为其子类):逐个 URL 打开 jar / 目录,
     * 把 `.class` 条目折算成类名登记。单条 URL 损坏/不可读不影响其余 URL。
     *
     * @param name 插件名。
     * @param loader 插件 ClassLoader。
     */
    private fun indexClasspath(name: String, loader: ClassLoader) {
        val urls = (loader as? URLClassLoader)?.getURLs() ?: return
        for (url in urls) {
            runCatching { indexUrl(name, url) }
        }
    }

    /**
     * 把一个 classpath URL 下的类名记入索引;类名重复时按注册顺序先到先得。
     *
     * @param name 插件名。
     * @param url classpath URL(仅支持 `file:` 协议的 jar 或目录)。
     */
    private fun indexUrl(name: String, url: URL) {
        if (url.protocol != "file") return
        val file = File(url.toURI())
        when {
            file.isDirectory -> file.walkTopDown()
                .filter { it.isFile && it.name.endsWith(CLASS_SUFFIX) }
                .forEach { classIndex.putIfAbsent(toClassName(it.relativeTo(file).path), name) }

            file.isFile && file.name.endsWith(".jar") -> JarFile(file).use { jar ->
                jar.entries().asSequence()
                    .filter {
                        !it.isDirectory &&
                            it.name.endsWith(CLASS_SUFFIX) &&
                            !it.name.startsWith("META-INF/")
                    }
                    .forEach { classIndex.putIfAbsent(toClassName(it.name), name) }
            }
        }
    }

    /** classpath 条目路径(`a/b/C.class`)→ 类名(`a.b.C`)。 */
    private fun toClassName(entryName: String): String =
        entryName.removeSuffix(CLASS_SUFFIX).replace('/', '.').replace('\\', '.')

    /**
     * 判定类是否归属于给定插件的 ClassLoader(仅用于无法枚举 classpath 的加载器回退路径)。
     *
     * 仅验"能加载"不够:插件加载器是**父委派**加载器,JDK/服务端类经父链全部可加载,会把每个栈帧
     * 归给迭代顺序靠前的插件。故要求该类的**定义加载器**是给定加载器自身或其子加载器
     * (Paper 为插件库创建的子加载器同样算归属),桩加载器(引导类加载器)定义的类一律不归属。
     *
     * @param loader 插件 ClassLoader。
     * @param className 全限定类名。
     * @return 类归属于该插件时为 true。
     */
    private fun tryLoad(loader: ClassLoader, className: String): Boolean = runCatching {
        val defined = loader.loadClass(className).classLoader ?: return@runCatching false
        generateSequence(defined) { it.parent }.any { it === loader }
    }.getOrDefault(false)

    /**
     * 已注册插件名列表(快照副本)。
     *
     * @return 当前注册的插件名集合。
     */
    fun pluginNames(): Set<String> = loaders.keys.toSet()

    private companion object {
        /** 类文件条目后缀。 */
        private const val CLASS_SUFFIX = ".class"
    }
}
