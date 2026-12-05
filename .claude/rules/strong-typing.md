# 强类型规范（防类型擦除漂移）

> 约束进程内数据载体的选型。核心立场：**JSON 是线上字节格式，不是进程内的数据结构**。
> `Map<String, Any?>` 只在真正动态键的场景合法，不是默认答案。

## 1. 桥/接口边界不强制 Map

业务桥契约 `ActionResult.ok(String outputJson)` 接受的是**已序列化的 JSON 文本**，
对序列化前的内部形态**零要求**。`Json.encode(value: Any?)` 对 data class 走
`Configuration.serialize` 逐字段反射，产出与等价 `linkedMapOf` **完全相同的 JSON 字节**。
因此「要过桥的所以只能用 Map」是误解——bridge 既不知道也不关心你用什么类型构造输出。

## 2. 默认规则：固定键结构必须 data class

一个返回值/中间结构的键集合在**编译期已知**时，**必须**用 `data class` 承载，不得用
`Map<String, Any?>` / `linkedMapOf` 拼装。理由：

| | data class | `Map<String, Any?>` |
|---|---|---|
| 键名拼错 | **编译失败** | 静默产出 null / 空值 |
| 值类型变化 | **编译失败** | 排序/比较静默归零（`as? Int ?: 0`） |
| 字段增删 | 编译器列出所有引用点 | 全靠记忆与搜索 |
| 跨函数传递 | 类型即文档 | 接收方只能猜键 |

**禁止「写完再当 JSON 读回来」模式**：同一进程内 `map["key"] as? Int` 取自己刚放进去的值，
是 type erasure 的直接代价——每一处都是运行时炸弹。排序、过滤、回读校验必须作用在
强类型字段上（`it.missingDepends.isNotEmpty()`），不是 Map 键上。

## 3. 例外（合法的 Map 使用）

以下场景键名**运行时才确定**，用 Map 是对的，不要硬造类型：

- `config.read` 返回的全部配置项（键来自用户磁盘文件，不是代码写的）
- `gamerules` 按世界分组的规则映射（规则名来自服务端枚举，运行期可变）
- 任意「键是数据、不是结构」的自由映射（如 `applied: Map<路径, 结果>`）

判别口诀：**键是你写的，就是结构，用 data class；键是数据给的，才是映射，用 Map。**

## 4. 序列化兼容约束

对外契约是线上 JSON 字节（面板/控制面按键名消费）。data class 化**不得改变键名**：

- 字段名与现行契约键逐字对齐（camelCase 字段 → 同名键，`Configuration.serialize` 默认行为）。
- 每个动作的输出加一条 **golden-json 测试**，断言序列化结果包含契约要求的键集合——
  防止重命名字段时无意间破坏面板。
- 注意 null 字段：`linkedMapOf("filterType" to null)` 会保留键，
  `Configuration.serialize` 对 null 字段的行为需与之一致核验（不一致时在 data class 上
  用可空类型 + 显式默认值或自定义序列化兜底，不得静默丢键）。

## 5. 项目既有约定（必须继承）

master 上 `BukkitInventoryBusinessProvider` 已确立范式：**强类型 data class 承载 + 序列化层
一次编码**，注释明示「直接读强类型字段，不用反射：反射会在字段改名时静默产出空串」。
任何新 Provider / 新动作集**必须**沿用该范式；规模化退回 Map 拼装视为架构漂移。

## 6. 参数打包对象不豁免

入参打包（`WorldUpdate` / `SpawnPoint` / `BorderUpdate`）用 data class 已是本项目的做法；
但**返回结果**同样适用——不能只在一半路径上强类型。

## 红线

- 新增固定键结构用 `Map<String, Any?>` 承载 = 评审打回。
- 进程内 `map["literal-key"] as? T` 读取自己刚写入的键 = 评审打回。
- 为「省一个 data class 声明」把 ≥3 个键的返回结构写成 linkedMapOf = 评审打回。
