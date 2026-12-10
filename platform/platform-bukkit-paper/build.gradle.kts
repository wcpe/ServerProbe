plugins {
    id("serverprobe.base")
}

// Paper tick 指标静态通路模块：编译 classpath 只有 compile-stubs 的 paper 形状桩——
// 严禁混入 ink.ptms 等 spigot 口径 API（同 FQN 遮蔽会让编译期真身不确定）。
// 输出字节码是普通的 invokestatic/invokeinterface，零反射。
dependencies {
    compileOnly(project(":compile-stubs"))
}
