package top.wcpe.mc.plugin.serverprobe.buildlogic

import top.wcpe.mc.testkit.dsl.HookContext
import top.wcpe.mc.testkit.dsl.ScenarioHook
import java.io.File
import java.nio.file.Files
import java.util.Properties

/** mc-testkit 铺模板时跳过顶层世界目录并设为超平坦。只在独立运行目录应用本轮地形。 */
class TerrainSetup : ScenarioHook {
    override fun run(context: HookContext) {
        val backend = context.backendRunDirs.entries.single()
        prepare(backend.key, backend.value)
    }

    internal fun prepare(name: String, directory: File) {
        require(name == "paper" || name == "terrain-paper" || name == "folia")
        if (name != "terrain-paper") {
            val worlds = if (name == "folia") listOf("world", "world_nether", "world_the_end") else listOf("world")
            val template = directory.resolve("terrain")
            check(!Files.isSymbolicLink(template.toPath()))
            for (world in worlds) {
                val source = template.resolve(world)
                check(source.resolve("level.dat").isFile && !Files.isSymbolicLink(source.toPath())) {
                    "预生成模板缺少有效的 $world，请重新准备地图"
                }
                check(!directory.resolve(world).exists()) { "拒绝覆盖已有世界 $world" }
            }
            worlds.forEach { Files.move(template.resolve(it).toPath(), directory.resolve(it).toPath()) }
        }
        if (name == "folia") return
        val properties = directory.resolve("server.properties")
        val values = Properties().apply { properties.inputStream().use { load(it) } }
        values.setProperty("level-type", "minecraft:normal")
        properties.outputStream().use { values.store(it, null) }
    }
}
