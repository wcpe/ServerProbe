package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core

/** 共享的游戏规则名单（读与写用同一份，避免两处漂移）。 */
internal object ServerOpsRules {

    /** 面板展示的常用游戏规则。 */
    val NAMES: List<String> = listOf(
        "doDaylightCycle", "doWeatherCycle", "doMobSpawning", "doMobLoot", "doTileDrops",
        "doEntityDrops", "doFireTick", "keepInventory", "mobGriefing", "naturalRegeneration",
        "randomTickSpeed", "sendCommandFeedback", "showDeathMessages", "announceAdvancements",
        "commandBlockOutput", "doInsomnia", "doImmediateRespawn", "fallDamage", "fireDamage",
        "drowningDamage", "freezeDamage", "playersSleepingPercentage", "spawnRadius",
    )
}
