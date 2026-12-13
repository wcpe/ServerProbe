plugins {
    id("serverprobe.base")
}

dependencies {
    // 仅编译桩，严禁混入 ink.ptms 等真身 API（同 FQN 遮蔽会让编译期真身不确定）。
    compileOnly(project(":compile-stubs"))
}
