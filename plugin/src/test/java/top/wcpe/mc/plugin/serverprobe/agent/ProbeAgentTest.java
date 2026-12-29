package top.wcpe.mc.plugin.serverprobe.agent;

import org.junit.jupiter.api.Test;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProbeAgentTest {

    @Test
    void dynamicAttachOnlyUpdatesInstrumentation() throws Exception {
        try (URLClassLoader loader = isolatedAgent()) {
            Class<?> agent = loader.loadClass(ProbeAgent.class.getName());
            Class<?> bridge = loader.loadClass(ProbeAgentBridge.class.getName());
            Method attach = agent.getMethod("agentmain", String.class, Instrumentation.class);
            List<String> calls = new ArrayList<>();
            try {
                for (int i = 0; i < 2; i++) {
                    Instrumentation handle = recordingHandle(calls);
                    attach.invoke(null, "", handle);
                    assertSame(handle, bridge.getMethod("getInstrumentation").invoke(null));
                    assertTrue(calls.isEmpty(), "动态加载不应安装启动插桩或追加 bootstrap 路径");
                    assertEquals(0L, bridge.getMethod("getPremainNanos").invoke(null));
                    assertEquals(0L, bridge.getMethod("getSampleIntervalMs").invoke(null));
                }
            } finally {
                // 若回归到动态挂载会启动采样的实现，失败时也要回收采样线程。
                agent.getMethod("stopStackSampler").invoke(null);
            }
        }
    }

    @Test
    void dynamicAttachPreservesExplicitStartupProfiling() throws Exception {
        try (URLClassLoader loader = isolatedAgent()) {
            Class<?> agent = loader.loadClass(ProbeAgent.class.getName());
            Class<?> bridge = loader.loadClass(ProbeAgentBridge.class.getName());
            try {
                // 用无插桩的 premain 降级路径验证启动采样，不修改测试 JVM 的引导类路径。
                agent.getMethod("premain", String.class, Instrumentation.class).invoke(null, "", null);
                Object started = bridge.getMethod("getPremainNanos").invoke(null);
                assertNotEquals(0L, started);
                assertTrue((long) bridge.getMethod("getSampleIntervalMs").invoke(null) > 0);
                Instrumentation handle = recordingHandle(new ArrayList<>());
                agent.getMethod("agentmain", String.class, Instrumentation.class).invoke(null, "", handle);
                assertSame(handle, bridge.getMethod("getInstrumentation").invoke(null));
                assertEquals(started, bridge.getMethod("getPremainNanos").invoke(null));
                bridge.getMethod("recordSpan", String.class, String.class, long.class, long.class)
                        .invoke(null, "enable", "TestPlugin", 0L, 1_000_000L);
                assertEquals("TestPlugin=1", bridge.getMethod("getPluginEnableTimings").invoke(null));
            } finally {
                agent.getMethod("stopStackSampler").invoke(null);
            }
        }
    }

    /** 每个用例独占一份静态数据桥和启动开关。 */
    private static URLClassLoader isolatedAgent() {
        URL classes = ProbeAgent.class.getProtectionDomain().getCodeSource().getLocation();
        return new URLClassLoader(new URL[]{classes}, ClassLoader.getSystemClassLoader().getParent());
    }

    private static Instrumentation recordingHandle(List<String> calls) {
        return (Instrumentation) Proxy.newProxyInstance(
                Instrumentation.class.getClassLoader(), new Class<?>[]{Instrumentation.class},
                (proxy, method, args) -> {
                    calls.add(method.getName());
                    return null;
                });
    }
}
