package top.wcpe.mc.plugin.serverprobe.api.enums;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * TickSampleSource 的序号兼容性测试。
 *
 * 旧常量的 ordinal 可能被历史序列化数据使用，新常量只能追加在末尾。
 */
class TickSampleSourceCompatibilityTest {

    @Test
    void 旧常量序号保持稳定且Folia来源追加在末尾() {
        assertEquals(0, TickSampleSource.PAPER_API.ordinal());
        assertEquals(1, TickSampleSource.NMS_RECENT_TPS.ordinal());
        assertEquals(2, TickSampleSource.SELF_SAMPLING.ordinal());
        assertEquals(3, TickSampleSource.UNAVAILABLE.ordinal());
        assertEquals(4, TickSampleSource.FOLIA_GLOBAL_REGION.ordinal());
    }
}
