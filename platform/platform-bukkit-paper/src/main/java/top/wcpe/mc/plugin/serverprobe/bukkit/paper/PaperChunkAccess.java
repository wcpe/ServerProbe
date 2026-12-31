package top.wcpe.mc.plugin.serverprobe.bukkit.paper;

import org.bukkit.Chunk;
import java.util.function.Predicate;

/** 将 Paper 可选重载隔离到使用编译桩的模块，便于旧版服务端回退。 */
public final class PaperChunkAccess {

    private PaperChunkAccess() {
    }

    /** 访问者只计数并始终拒绝匹配。触发惰性过滤，同时检查服务端是否遵守过滤约定。 */
    public static boolean visitWithoutSnapshots(Chunk chunk, Predicate<?> visitor) {
        return chunk.getTileEntities(visitor, false).isEmpty();
    }
}
