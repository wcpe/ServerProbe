package top.wcpe.mc.plugin.serverprobe.core.bridge

/**
 * 引导和热重载时同步发布事件出口与监听状态。实际派发只读一次引用，
 * 不占用生命周期锁，也不在玩家连接线程查询配置、解析实例文件或建立连接。
 */
internal class PlayerEventRoute {
    @Volatile
    private var sink: ((String, Map<String, String>) -> Unit)? = null

    private var observer: ((Boolean) -> Unit)? = null

    @Synchronized
    fun bind(listener: (Boolean) -> Unit): AutoCloseable {
        check(observer == null) { "玩家路由监听器已装配" }
        if (sink != null) listener(true)
        observer = listener
        return AutoCloseable { unbind(listener) }
    }

    @Synchronized
    private fun unbind(listener: (Boolean) -> Unit) {
        if (observer !== listener) return
        observer = null
        if (sink != null) listener(false)
    }

    @Synchronized
    fun publish(next: ((String, Map<String, String>) -> Unit)?) {
        val changed = (sink == null) != (next == null)
        sink = next
        if (changed) observer?.invoke(next != null)
    }

    fun emit(type: String, fields: Map<String, String>) {
        sink?.invoke(type, fields)
    }
}
