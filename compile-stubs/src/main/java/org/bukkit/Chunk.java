package org.bukkit;

import java.util.Collection;
import java.util.function.Predicate;

/** Paper 区块过滤接口的编译形状。运行时由服务端提供，桩类不入发行包。 */
public interface Chunk {

    /** 先对每个方块实体执行过滤，只有命中时才需要创建方块状态。 */
    Collection<?> getTileEntities(Predicate<?> filter, boolean useSnapshot);
}
