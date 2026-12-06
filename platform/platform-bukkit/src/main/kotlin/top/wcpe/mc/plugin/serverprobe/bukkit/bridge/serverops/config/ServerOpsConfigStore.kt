package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsControl

/**
 * `serverops` 域的配置文件托管：目录登记、读取、写入与备份。
 *
 * ## 只开放固定清单
 *
 * 不接受任意路径：可改的文件是写死的（`server.properties` / `bukkit.yml` / `spigot.yml` /
 * `commands.yml` / Paper 的两份主配置），且路径解析后必须仍落在服务端根目录内。
 * 否则一个带 `../` 的 payload 就能写到服务端目录之外——而本动作是可由面板触发的。
 *
 * ## 每次写入都先备份
 *
 * 配置改坏了就是开不了服。写入前落一份 `<文件名>.bak-<时间戳>`，回执里带备份文件名；
 * 只保留最近 [BACKUP_KEEP] 份，避免目录里堆积。
 *
 * ## 生效时机不许含糊
 *
 * 这些文件由服务端启动时读取，写盘后**不会**立即生效（只有 [ServerOpsControl] 里那些走
 * Bukkit API 的动作是即时的）。因此每条回执都带 `applies: restart`，不假装热生效。
 */
internal object ServerOpsConfigStore {

    /** 单文件读取上限；避免把巨型文件误当配置拉进回执。 */
    private const val MAX_BYTES = 2L * 1024 * 1024

    /** 单次展开的配置项上限（面板也渲染不下更多）。 */
    private const val MAX_ENTRIES = 5000

    /** 保留的历史备份份数。 */
    private const val BACKUP_KEEP = 5

    private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")

    /** 同一时间戳内的持久比较次序；写入路径串行化，序号只在同毫秒撞名时起决定作用。 */
    private val backupSequence = AtomicLong()

    /** 托管文件的格式。 */
    enum class Format { YAML, PROPERTIES }

    /** 一个托管文件。 */
    data class ManagedFile(
        val id: String,
        val label: String,
        val relative: String,
        val format: Format,
        val applies: String,
        val note: String,
    )

    /** 托管清单（顺序即面板展示顺序）。 */
    val FILES: List<ManagedFile> = listOf(
        ManagedFile("server.properties", "server.properties", "server.properties", Format.PROPERTIES, "restart", "端口、MOTD、难度、正版验证等启动参数"),
        ManagedFile("bukkit.yml", "bukkit.yml", "bukkit.yml", Format.YAML, "restart", "刷怪上限、自动保存、权限默认值"),
        ManagedFile("spigot.yml", "spigot.yml", "spigot.yml", Format.YAML, "restart", "Spigot 异步/合并/消息与实体范围参数"),
        ManagedFile("commands.yml", "commands.yml", "commands.yml", Format.YAML, "restart", "命令别名与重写规则"),
        ManagedFile("paper-global.yml", "config/paper-global.yml", "config/paper-global.yml", Format.YAML, "restart", "Paper 全局优化与反作弊开关"),
        ManagedFile("paper-world-defaults.yml", "config/paper-world-defaults.yml", "config/paper-world-defaults.yml",
            Format.YAML, "restart", "Paper 世界默认参数（主要对新区生效）"),
    )

    /** 服务端根目录：Worker 启动实例时 cwd 就是实例目录。 */
    fun root(): File {
        val property = System.getProperty("user.dir").orEmpty()
        val base = if (property.isNotBlank()) File(property) else File(".")
        return runCatching { base.canonicalFile }.getOrElse { base.absoluteFile }
    }

    /** 清单总览：每个文件的存在性、大小与修改时间。 */
    fun catalog(): ConfigCatalogResult = ConfigCatalogResult(
        files = FILES.map { describe(it) },
    )

    /** 读一个托管文件的全部配置项。 */
    fun read(fileId: String): ConfigReadResult {
        val managed = require(fileId)
        val file = resolve(managed)
        if (!file.isFile) throw ServerOpsFailure.missing(managed.relative + " 不存在")
        val entries = ServerOpsValues.entries(managed.format, loadText(file, managed.format), MAX_ENTRIES)
            .map { entry ->
                if (ServerOpsRedaction.isSensitive(entry.path)) entry.copy(value = ServerOpsRedaction.MASK) else entry
            }
        return ConfigReadResult(
            file = managed.id,
            label = managed.label,
            relative = managed.relative,
            format = managed.format.name.lowercase(),
            applies = managed.applies,
            note = managed.note,
            exists = true,
            sizeBytes = file.length(),
            modifiedAt = file.lastModified(),
            total = entries.size,
            truncated = entries.size >= MAX_ENTRIES,
            entries = entries,
        )
    }

    /** 写入（新建或覆盖）一个配置项。全局串行化读改写，避免并发请求互相覆盖已确认的修改。 */
    @Synchronized
    fun set(fileId: String, key: String, rawValue: Any?, raw: Boolean): ConfigSetResult {
        val managed = require(fileId)
        val file = resolve(managed)
        if (!file.isFile) throw ServerOpsFailure.missing(managed.relative + " 不存在（不支持凭空新建托管文件）")
        val text = loadText(file, managed.format)
        val stored: String
        val created: Boolean
        val written = when (managed.format) {
            Format.YAML -> {
                val editor = YamlTextEditor(text)
                stored = ServerOpsValues.yamlScalar(rawValue, raw)
                created = editor.set(YamlTextEditor.pathOf(key), stored)
                editor.render()
            }
            Format.PROPERTIES -> {
                val editor = PropertiesTextEditor(text)
                stored = ServerOpsValues.propertiesValue(rawValue)
                created = editor.set(key.trim(), stored)
                editor.render()
            }
        }
        validateCandidate(managed.format, written)
        val backup = backup(file)
        write(file, written, managed.format)
        return ConfigSetResult(
            file = managed.id,
            key = key,
            value = ServerOpsRedaction.redact(key, stored),
            created = created,
            applies = managed.applies,
            backup = backup.name,
        )
    }

    /** 删除一个配置项。与写入共用同一把锁，覆盖完整的读改写窗口。 */
    @Synchronized
    fun unset(fileId: String, key: String): ConfigUnsetResult {
        val managed = require(fileId)
        val file = resolve(managed)
        if (!file.isFile) throw ServerOpsFailure.missing(managed.relative + " 不存在")
        val text = loadText(file, managed.format)
        val result = when (managed.format) {
            Format.YAML -> YamlTextEditor(text).let { editor ->
                val hit = editor.remove(YamlTextEditor.pathOf(key))
                hit to editor.render()
            }
            Format.PROPERTIES -> PropertiesTextEditor(text).let { editor ->
                val hit = editor.remove(key.trim())
                hit to editor.render()
            }
        }
        if (!result.first) throw ServerOpsFailure.noKey(managed.relative + " 里没有 " + key)
        validateCandidate(managed.format, result.second)
        val backup = backup(file)
        write(file, result.second, managed.format)
        return ConfigUnsetResult(
            file = managed.id,
            key = key,
            removed = true,
            applies = managed.applies,
            backup = backup.name,
        )
    }

    // ---------- 内部 ----------

    private fun describe(managed: ManagedFile): ConfigFileInfo {
        val file = resolve(managed)
        val exists = file.isFile
        return ConfigFileInfo(
            file = managed.id,
            label = managed.label,
            relative = managed.relative,
            format = managed.format.name.lowercase(),
            applies = managed.applies,
            note = managed.note,
            exists = exists,
            sizeBytes = if (exists) file.length() else 0L,
            modifiedAt = if (exists) file.lastModified() else 0L,
        )
    }

    private fun require(fileId: String): ManagedFile =
        FILES.firstOrNull { it.id == fileId } ?: throw ServerOpsFailure.unmanaged("不托管配置文件：" + fileId)

    private fun resolve(managed: ManagedFile): File {
        val root = root()
        val target = File(root, managed.relative)
        val canonical = runCatching { target.canonicalFile }.getOrElse { error ->
            throw ServerOpsFailure.invalid("无法解析路径：" + managed.relative + "（" + error.message + "）")
        }
        val rootPrefix = root.path + File.separator
        if (!canonical.path.startsWith(rootPrefix)) {
            throw ServerOpsFailure.unmanaged("路径越界：" + managed.relative)
        }
        return canonical
    }

    private fun loadText(file: File, format: Format): String {
        if (file.length() > MAX_BYTES) throw ServerOpsFailure.invalid("文件超过 2MB，拒绝在线编辑")
        val bytes = Files.readAllBytes(file.toPath())
        if (format != Format.PROPERTIES) {
            return String(bytes, StandardCharsets.UTF_8)
        }
        // 读入字符集与写出格式分开，对齐服务端自身的读取规则：新版服务端优先按严格
        // UTF-8 解码 server.properties，失败才回退 ISO-8859-1；旧版只认 ISO-8859-1。
        // 用错字符集读入再经 store 转义写回，会把未修改的中文 MOTD 永久写成乱码。
        // 严格解码失败即存在非法 UTF-8 字节，按服务端规则回退 ISO-8859-1；不做部分解码。
        return runCatching {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes))
                .toString()
        }.getOrElse { String(bytes, StandardCharsets.ISO_8859_1) }
    }

    /**
     * 写出字符集：properties 编辑器经 `Properties.store(OutputStream)` 把非 ASCII
     * 全部转义成 `\uXXXX`，产物是纯 ASCII，新版（UTF-8）与旧版（ISO-8859-1）
     * 服务端都能正确读回；YAML 是 UTF-8。
     */
    private fun charsetOf(format: Format): java.nio.charset.Charset =
        if (format == Format.PROPERTIES) StandardCharsets.ISO_8859_1 else StandardCharsets.UTF_8

    private fun write(file: File, text: String, format: Format) {
        val directory = file.parentFile ?: throw ServerOpsFailure.invalid("目标文件没有父目录")
        if (!directory.isDirectory) directory.mkdirs()
        val temp = File(directory, file.name + ".tmp-serverops-" + UUID.randomUUID())
        try {
            // 先以仅所有者可读写创建空文件；写完再继承原权限，避免 0444 让临时文件自身不可写。
            val ownerOnly = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
            runCatching { Files.createFile(temp.toPath(), ownerOnly) }.recoverCatching { Files.createFile(temp.toPath()) }
            copyAcl(file, temp)
            Files.write(temp.toPath(), text.toByteArray(charsetOf(format)))
            copyPermissions(file, temp)
            val atomic = runCatching {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            }
            if (atomic.isFailure) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (temp.isFile) temp.delete()
        }
    }

    /** POSIX 系统上保留原文件权限，避免 0600 的凭据文件被替换成umask 默认值。 */
    private fun copyPermissions(source: File, target: File) {
        runCatching {
            val permissions = Files.getPosixFilePermissions(source.toPath())
            Files.setPosixFilePermissions(target.toPath(), permissions)
        }
        copyAcl(source, target)
    }

    private fun copyAcl(source: File, target: File) {
        runCatching {
            val sourceAcl = Files.getFileAttributeView(source.toPath(), AclFileAttributeView::class.java)
            val targetAcl = Files.getFileAttributeView(target.toPath(), AclFileAttributeView::class.java)
            if (sourceAcl != null && targetAcl != null) targetAcl.acl = sourceAcl.acl
        }
    }

    /** 写盘前用服务端同族解析器校验候选文本；坏 YAML 不备份、不替换原文件。 */
    private fun validateCandidate(format: Format, text: String) {
        if (format != Format.YAML) return
        runCatching {
            val configuration = org.bukkit.configuration.file.YamlConfiguration()
            configuration.loadFromString(text)
        }.onFailure {
            throw ServerOpsFailure.invalid("编辑结果不是合法 YAML，已拒绝写盘：" + (it.message ?: it.javaClass.simpleName))
        }
    }

    /** 落一份带时间戳的备份，并清理旧备份。 */
    private fun backup(file: File): File {
        val unique = UUID.randomUUID().toString().substring(0, 8)
        val sequence = backupSequence.incrementAndGet().toString().padStart(12, '0')
        val target = File(file.parentFile, file.name + ".bak-" + LocalDateTime.now().format(STAMP) + "-" + sequence + "-" + unique)
        // COPY_ATTRIBUTES 尽力保留属组/属主/权限位：只拷内容再套原权限位，
        // 会在备份属组与原文件属组不一致时把凭据开放给错误的用户组。
        Files.copy(file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
        // 备份与原文件同为含凭据配置：自定义 ACL 与权限位一并复制，
        // 不能让共享主机上原本读不到原文件的账号从备份里读到。
        copyAcl(file, target)
        copyPermissions(file, target)
        pruneBackups(file)
        return target
    }

    private fun pruneBackups(file: File) {
        val prefix = file.name + ".bak-"
        val backups = file.parentFile?.listFiles { candidate -> candidate.isFile && candidate.name.startsWith(prefix) }
            ?: return
        backups.sortedBy { it.name }.dropLast(BACKUP_KEEP).forEach { it.delete() }
    }
}
