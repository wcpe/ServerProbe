package top.wcpe.mc.plugin.serverprobe.core.cpu

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URL
import java.net.URLClassLoader

/**
 * [PluginClassLoaderRegistry] 归并逻辑单测。
 *
 * 归属判定以**定义加载器**为准:注册后类归属插件仅当该类由该加载器(或其子加载器)定义,
 * 经父委派"能加载"的 JDK/服务端类归 null,且"无归属"结果被缓存(二次查询不再遍历)。
 */
class PluginClassLoaderRegistryTest {

    @Test
    fun `已注册的类可归并到插件`() {
        val registry = PluginClassLoaderRegistry()
        registry.register("TestPlugin", definingLoader())

        val owner = registry.ownerOf(PluginClassLoaderRegistryTest::class.java.name)
        assertEquals("TestPlugin", owner)
    }

    /**
     * `loaderOf` 是「插件名 → 加载器」的正向查表，与 `ownerOf`（类名 → 插件）方向相反。
     *
     * 回归防线：插件元数据曾把**插件名**丢给 `ownerOf`，后者把它当类名去
     * `loadClass` → 必然失败 → 遍历全部 ClassLoader → 写「无归属」缓存。
     * 60+ 插件时每枚举一次就是 60+ 轮全量遍历，直接把 plugin_list 拖过 MCP 同步超时。
     */
    @Test
    fun `loaderOf 按插件名 O(1) 直取且两者语义不互换`() {
        val registry = PluginClassLoaderRegistry()
        val loader = definingLoader()
        registry.register("TestPlugin", loader)

        assertSame(loader, registry.loaderOf("TestPlugin"), "正向查表应直接命中")
        assertNull(registry.loaderOf("NotRegistered"), "未注册返回 null")
        // 反向查：插件名不是类名，不应解析出归属
        assertNull(registry.ownerOf("TestPlugin"), "插件名当类名查应无归属——这正是旧实现的错误前提")
    }

    /**
     * 构造"真正定义测试类"的加载器:URL 指向测试类所在目录、父加载器为引导加载器,
     * 由它 [ClassLoader.loadClass] 定义出的类其定义加载器即该加载器(模拟插件自有类)。
     */
    private fun definingLoader(): URLClassLoader =
        URLClassLoader(arrayOf(PluginClassLoaderRegistryTest::class.java.protectionDomain.codeSource.location), null)

    @Test
    fun `无法加载的类归 null`() {
        val registry = PluginClassLoaderRegistry()
        val loader = URLClassLoader(arrayOf<URL>(), javaClass.classLoader)
        registry.register("TestPlugin", loader)

        assertNull(registry.ownerOf("com.nonexistent.UnknownClass"))
        // 无归属结果应被缓存:再次查询仍为 null
        assertNull(registry.ownerOf("com.nonexistent.UnknownClass"))
    }

    @Test
    fun `未注册任何插件时全部归 null`() {
        val registry = PluginClassLoaderRegistry()
        assertNull(registry.ownerOf("java.lang.String"))
    }

    @Test
    fun `注销后类归属被清空`() {
        val registry = PluginClassLoaderRegistry()
        registry.register("TestPlugin", definingLoader())
        val className = PluginClassLoaderRegistryTest::class.java.name
        assertEquals("TestPlugin", registry.ownerOf(className))

        registry.unregister("TestPlugin")
        // 注销清空缓存,类不再归属任何插件
        assertNull(registry.ownerOf(className))
    }

    /**
     * 父委派不等于插件自有类:插件 ClassLoader 经父加载器能加载 **JDK 类**,但那不是插件贡献的类,
     * 不得把 JDK 类归属给插件(否则 CPU 归因会把全部 java.* 帧算到某个插件头上)。
     */
    @Test
    fun `父委派可见的 JDK 类不得归属插件`() {
        val registry = PluginClassLoaderRegistry()
        registry.register("TestPlugin", URLClassLoader(arrayOf<URL>(), javaClass.classLoader))
        assertNull(registry.ownerOf("java.lang.String"), "JDK 类不应归属任何插件(父委派≠插件自有类)")
    }

    /**
     * 回归防线：类归属不得再用 `loadClass` 探测未命中的类。
     *
     * 旧实现对每个未命中的类名遍历全部插件 ClassLoader 调 `loadClass`——失败要构造
     * ClassNotFoundException(填栈 trace)并扫 jar；采样 1 秒一轮 × 260 线程 × 40 帧，不断冒出的
     * 新类名会把异步采样线程烧到 ~100% CPU。现由 classpath 静态索引判定：查不到即无归属，
     * 一次 `loadClass` 都不该发生。
     */
    @Test
    fun `未命中的类不触发 loadClass 探测`() {
        val registry = PluginClassLoaderRegistry()
        val loader = CountingClassLoader(arrayOf<URL>(), javaClass.classLoader)
        registry.register("TestPlugin", loader)

        assertNull(registry.ownerOf("com.nonexistent.UnknownClass"))
        assertEquals(0, loader.loadCalls, "未命中类不应触发 loadClass(异常探测)")
    }

    /** 记录 `loadClass` 调用次数的 URLClassLoader 替身。 */
    private class CountingClassLoader(urls: Array<URL>, parent: ClassLoader) : URLClassLoader(urls, parent) {
        var loadCalls = 0
            private set

        public override fun loadClass(name: String, resolve: Boolean): Class<*> {
            loadCalls++
            return super.loadClass(name, resolve)
        }
    }

    @Test
    fun `插件名集合正确`() {
        val registry = PluginClassLoaderRegistry()
        val loader = URLClassLoader(arrayOf<URL>(), javaClass.classLoader)
        registry.register("A", loader)
        registry.register("B", loader)
        assertEquals(setOf("A", "B"), registry.pluginNames())
    }
}
