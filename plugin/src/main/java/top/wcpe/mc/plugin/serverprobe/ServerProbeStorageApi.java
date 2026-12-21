package top.wcpe.mc.plugin.serverprobe;

import top.wcpe.mc.plugin.serverprobe.api.store.MetricStore;
import top.wcpe.mc.plugin.serverprobe.api.store.MetricStoreRegistration;
import top.wcpe.mc.plugin.serverprobe.core.store.SwitchingMetricStore;
import top.wcpe.taboolib.ioc.bean.BeanContainer;

/**
 * 跨插件存储扩展门面。
 *
 * 第三方插件仅能通过 {@link #install(MetricStore)} 注册一个 {@link MetricStore}；读取 API 仍由
 * {@link top.wcpe.mc.plugin.serverprobe.api.ServerProbeAPI} 单独提供，因此存储写入能力不会混入只读 API。
 */
public final class ServerProbeStorageApi {

    /** 保留 Kotlin object 曾提供的实例字段，兼容显式引用该字段的 Java 消费者。 */
    public static final ServerProbeStorageApi INSTANCE = new ServerProbeStorageApi();

    private ServerProbeStorageApi() {
    }

    /**
     * 安装第三方存储并返回卸载句柄。
     *
     * ServerProbe 尚未就绪、或已有第三方存储时会抛出明确异常；调用方应在自身启用后调用，
     * 并在禁用时关闭返回的句柄以恢复默认存储。
     */
    public static final MetricStoreRegistration install(MetricStore store) {
        if (store == null) {
            throw new NullPointerException("store");
        }
        SwitchingMetricStore switchingStore = BeanContainer.INSTANCE.getBean(SwitchingMetricStore.class, null);
        if (switchingStore == null) {
            throw new IllegalStateException("ServerProbe 存储服务尚未就绪");
        }
        return switchingStore.install(store);
    }
}
