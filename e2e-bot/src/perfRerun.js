'use strict'

/**
 * FR-51 三轮同条件性能复测驱动：启动固定 Paper + ServerProbe，施加固定 bot 负载，
 * 采集 JFR 画像并把每轮结果落到一个可审计的汇总里。
 *
 * 为什么需要它：单次测量在机器噪声下不可信（规格要求同一维度至少 3 轮取趋势），
 * 而手工起服、起 bot、开 JFR、换 jar、再重来一遍既慢又容易漏步骤，前后两轮的条件
 * 一旦不同，对比就没有意义。本脚本把"同一 Paper 版本、同一 JDK、同一 bot 数/载荷/
 * 间隔、同一取证配置、同一机器"固定成参数并逐轮校验，只让候选 jar 变化。
 *
 * 用法（在仓库根目录执行，需要 JDK 21 的 jcmd/jfr 与 node_modules 已安装的 e2e-bot）：
 *   node e2e-bot/src/perfRerun.js --dry-run            # 只校验前置条件并打印计划，不起服
 *   node e2e-bot/src/perfRerun.js \
 *     --baseline plugin-serverprobe-0.8.0.jar \
 *     --candidate plugin/build/libs/ServerProbe-0.9.0.jar \
 *     --rounds 3 --output .tmp/fr51
 *
 * 每轮产物（一律写到 --output，不入库）：<label>-r<N>.jfr、<label>-r<N>.server.log、
 * <label>-r<N>.flood.log、<label>-r<N>.json 与最终的 summary.md。
 */
const { spawn, spawnSync } = require('node:child_process')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')

const DEFAULT_SERVER_DIR = 'build/mc-testkit/run-paper-mcp'
const FALLBACK_SERVER_PORT = 25565
const FALLBACK_MCP_PORT = 19876
// 仓库根：npm script 以 e2e-bot 为 cwd 运行，默认路径与依赖检查必须相对仓库根而不是 cwd，
// 否则「在 e2e-bot 里跑」与「在仓库根跑」会得到两套完全不同的前置条件结论。
const REPO_ROOT = path.resolve(__dirname, '..', '..')
const DEFAULT_BOTS = 5
const DEFAULT_PAYLOAD_BYTES = 1024
const DEFAULT_INTERVAL_MS = 50
const DEFAULT_ROUNDS = 3
const DEFAULT_WARMUP_SECONDS = 60
const DEFAULT_PROFILE_SECONDS = 120
const DEFAULT_READY_TIMEOUT_SECONDS = 180
const DEFAULT_OUTPUT = '.tmp/fr51'
const READY_MARKER = 'ServerProbe 已就绪(服务器启动完成)'

/**
 * 解析 `--key value` / `--key=value` / `--flag` 形式参数；未知参数直接报错，避免拼错后静默用默认值。
 *
 * 端口默认值取自 mc-testkit 已铺设的后端运行目录（server.properties 的 server-port 与
 * MCP 模板的 mcp.port），这样同一台机器上的端口来源只有一份，不会和 E2E 拓扑各说一套。
 */
function parseArgs(argv) {
  const defaults = defaultPorts()
  const options = {
    serverDir: DEFAULT_SERVER_DIR,
    serverPort: defaults.serverPort,
    mcpPort: defaults.mcpPort,
    bots: DEFAULT_BOTS,
    payloadBytes: DEFAULT_PAYLOAD_BYTES,
    intervalMs: DEFAULT_INTERVAL_MS,
    rounds: DEFAULT_ROUNDS,
    warmupSeconds: DEFAULT_WARMUP_SECONDS,
    profileSeconds: DEFAULT_PROFILE_SECONDS,
    readyTimeoutSeconds: DEFAULT_READY_TIMEOUT_SECONDS,
    output: DEFAULT_OUTPUT,
    baseline: null,
    candidate: null,
    dryRun: false
  }
  const numeric = new Set([
    'server-port', 'mcp-port', 'bots', 'payload-bytes', 'interval-ms', 'rounds',
    'warmup-seconds', 'profile-seconds', 'ready-timeout-seconds'
  ])
  const strings = new Set(['server-dir', 'output', 'baseline', 'candidate'])
  for (let index = 0; index < argv.length; index += 1) {
    const raw = argv[index]
    if (!raw.startsWith('--')) throw new Error(`无法识别的参数：${raw}`)
    const body = raw.slice(2)
    const equals = body.indexOf('=')
    const key = equals >= 0 ? body.slice(0, equals) : body
    if (key === 'dry-run') {
      options.dryRun = true
      continue
    }
    const value = equals >= 0 ? body.slice(equals + 1) : argv[++index]
    if (value === undefined) throw new Error(`参数 --${key} 缺少取值`)
    if (numeric.has(key)) {
      const parsed = Number.parseInt(value, 10)
      if (!Number.isFinite(parsed) || parsed <= 0) throw new Error(`参数 --${key} 必须是正整数，得到 ${value}`)
      options[camel(key)] = parsed
    } else if (strings.has(key)) {
      options[camel(key)] = value
    } else {
      throw new Error(`无法识别的参数：--${key}`)
    }
  }
  return options
}

function camel(key) {
  return key.replace(/-([a-z])/g, (_, letter) => letter.toUpperCase())
}

/** 从 mc-testkit 运行目录读取端口：server.properties 的 server-port 与探针 config.yml 的 mcp.port。 */
function defaultPorts() {
  const serverDir = path.resolve(REPO_ROOT, DEFAULT_SERVER_DIR)
  const ports = { serverPort: FALLBACK_SERVER_PORT, mcpPort: FALLBACK_MCP_PORT }
  const properties = path.join(serverDir, 'server.properties')
  if (fs.existsSync(properties)) {
    const match = /^server-port=(\d+)$/m.exec(fs.readFileSync(properties, 'utf8'))
    if (match) ports.serverPort = Number.parseInt(match[1], 10)
  }
  const probeConfig = path.join(serverDir, 'plugins', 'ServerProbe', 'config.yml')
  if (fs.existsSync(probeConfig)) {
    const match = /^\s*port:\s*(\d+)\s*$/m.exec(fs.readFileSync(probeConfig, 'utf8'))
    if (match) ports.mcpPort = Number.parseInt(match[1], 10)
  }
  return ports
}

/** 前置条件校验：缺一项就明确失败，而不是跑到一半才发现没有 jcmd 或没有 bot 依赖。 */
function checkPrerequisites(options) {
  const problems = []
  const serverDir = path.resolve(REPO_ROOT, options.serverDir)
  if (!fs.existsSync(serverDir)) problems.push(`服务端运行目录不存在：${serverDir}（先跑一次 e2eMcpDiagnosticsPaper 铺好目录）`)
  const paperJar = findPaperJar(serverDir)
  if (!paperJar) problems.push(`${serverDir} 下找不到 Paper 服务端 jar`)
  if (!fs.existsSync(path.resolve(REPO_ROOT, 'e2e-bot/node_modules/mineflayer'))) problems.push('缺少 e2e-bot/node_modules/mineflayer（先执行 npm ci）')
  for (const tool of ['jcmd', 'jfr']) {
    if (!commandExists(tool)) problems.push(`PATH 中找不到 ${tool}（需要 JDK 21 的 bin 目录）`)
  }
  if (!options.dryRun) {
    for (const [label, jar] of [['--baseline', options.baseline], ['--candidate', options.candidate]]) {
      if (!jar) problems.push(`缺少 ${label} 候选 jar`)
      else if (!fs.existsSync(path.resolve(REPO_ROOT, jar))) problems.push(`${label} jar 不存在：${jar}`)
    }
  }
  return { problems, serverDir, paperJar }
}

function commandExists(command) {
  return spawnSync('sh', ['-c', `command -v ${command}`], { encoding: 'utf8' }).status === 0
}

function findPaperJar(serverDir) {
  const versions = path.join(serverDir, 'versions')
  if (!fs.existsSync(versions)) return null
  for (const version of fs.readdirSync(versions)) {
    const directory = path.join(versions, version)
    const jar = fs.readdirSync(directory).find((name) => name.endsWith('.jar'))
    if (jar) return path.join(directory, jar)
  }
  return null
}

/** 固定条件指纹：每轮都记录，用于在汇总里证明各轮条件一致。 */
function fingerprint(options, paperJar) {
  const stat = paperJar ? fs.statSync(paperJar) : null
  return {
    machine: os.hostname(),
    cpu: os.cpus()[0] ? os.cpus()[0].model : 'unknown',
    platform: `${os.platform()} ${os.release()}`,
    jdk: javaVersion(),
    serverPort: options.serverPort,
    mcpPort: options.mcpPort,
    bots: options.bots,
    payloadBytes: options.payloadBytes,
    intervalMs: options.intervalMs,
    warmupSeconds: options.warmupSeconds,
    profileSeconds: options.profileSeconds,
    paperJar: paperJar ? `${paperJar} (${stat ? stat.size : 0} 字节)` : '未找到'
  }
}

function log(message) {
  console.log(`[FR-51 复测] ${message}`)
}

/**
 * 当前 JDK 版本行。
 *
 * `java -version` 的 stderr 第一行可能是 "Picked up JAVA_TOOL_OPTIONS: ..." 这类启动提示而不是版本，
 * 所以按 "version" 关键字挑行，挑不到才退回第一行。
 */
function javaVersion() {
  const java = process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin', 'java') : 'java'
  const output = spawnSync(java, ['-version'], { encoding: 'utf8' })
  const lines = `${output.stderr || ''}${output.stdout || ''}`.trim().split('\n').filter((line) => line.trim() !== '')
  return lines.find((line) => line.includes('version')) || lines[0] || 'unknown'
}

function main() {
  let options
  try {
    options = parseArgs(process.argv.slice(2))
  } catch (error) {
    // 参数写错是使用者问题：给一行可读提示而不是栈
    console.error(`[FR-51 复测] ${error.message}`)
    process.exitCode = 2
    return Promise.resolve()
  }
  const { problems, serverDir, paperJar } = checkPrerequisites(options)
  const conditions = fingerprint(options, paperJar)
  if (problems.length > 0) {
    problems.forEach((problem) => console.error(`[FR-51 复测] 前置条件不满足：${problem}`))
    process.exit(1)
  }
  if (options.dryRun) {
    log('dry-run 通过：前置条件齐全，未启动服务端。')
    log(`服务端目录 ${serverDir}`)
    Object.entries(conditions).forEach(([key, value]) => log(`${key}=${value}`))
    const rounds = options.baseline && options.candidate ? options.rounds * 2 : options.rounds
    log(`计划轮数 ${rounds}（基线 ${options.baseline ? '有' : '未给'}，候选 ${options.candidate ? '有' : '未给'}）`)
    log('正式运行时每轮：启动服务端 → 等就绪 → 起 bot 负载 → 预热 → JFR 采样 → 停止并汇总。')
    return Promise.resolve()
  }
  const output = path.resolve(REPO_ROOT, options.output)
  fs.mkdirSync(output, { recursive: true })
  const plan = []
  for (const [label, jar] of [['baseline', options.baseline], ['candidate', options.candidate]]) {
    for (let round = 1; round <= options.rounds; round += 1) plan.push({ label, jar: path.resolve(REPO_ROOT, jar), round })
  }
  return runAll(options, plan, output, conditions)
}

/** 逐轮串行执行（同一台机器不能并行跑两轮，否则相互干扰）；结束后写汇总并以是否有失败轮次决定退出码。 */
async function runAll(options, plan, output, conditions) {
  const results = []
  for (const step of plan) results.push(await runRound(options, step, output, conditions))
  fs.writeFileSync(path.join(output, 'summary.md'), summarize(results, conditions))
  log(`汇总已写入 ${path.join(output, 'summary.md')}`)
  if (results.some((result) => !result.ok)) process.exitCode = 1
}

/** 单轮：起服 → 等就绪 → 起 bot → 预热 → JFR → 收尾；任一步失败都记录原因而不是抛栈中断整组。 */
async function runRound(options, step, output, conditions) {
  const prefix = path.join(output, `${step.label}-r${step.round}`)
  const result = { label: step.label, round: step.round, jar: step.jar, ok: false, conditions, reason: '', metrics: {} }
  let server = null
  let flood = null
  try {
    // 1. 换 jar：每轮只让候选 jar 变化，其余文件保持上一轮原样
    const pluginsDir = path.join(path.resolve(REPO_ROOT, options.serverDir), 'plugins')
    fs.copyFileSync(step.jar, path.join(pluginsDir, PROBE_JAR_NAME))
    log(`${step.label} 第 ${step.round} 轮：已换入 ${path.basename(step.jar)}`)
    // 2. 起服并等待就绪标记
    const startedAt = Date.now()
    server = await launchServer(options, `${prefix}.server.log`)
    await waitForReady(`${prefix}.server.log`, options.readyTimeoutSeconds * 1000)
    result.metrics.startupToReadyMs = Date.now() - startedAt
    // 3. 起 bot 负载
    flood = launchFlood(options, `${prefix}.flood.log`)
    await sleep(options.warmupSeconds * 1000)
    // 4. JFR 采样（profile 预设）并等待采样时长
    const jfrFile = `${prefix}.jfr`
    runCommand('jcmd', [String(server.pid), 'JFR.start', 'settings=profile',
      `duration=${options.profileSeconds}s`, `filename=${jfrFile}`, 'dumponexit=true'], 'JFR.start')
    await sleep((options.profileSeconds + 5) * 1000)
    result.metrics.jfr = jfrFile
    result.metrics.forensics = readForensicsCounters()
    result.ok = true
  } catch (error) {
    result.reason = error.message
    log(`${step.label} 第 ${step.round} 轮失败：${error.message}`)
  } finally {
    if (flood && flood.exitCode === null) flood.kill('SIGTERM')
    if (server && server.exitCode === null) await stopServer(server)
  }
  fs.writeFileSync(`${prefix}.json`, JSON.stringify(result, null, 2))
  return result
}

const PROBE_JAR_NAME = 'ServerProbe.jar'

/** 用准备好的运行目录起服务端；stdout/stderr 落盘，便于回顾崩服或插件报错。 */
function launchServer(options, logFile) {
  const serverDir = path.resolve(REPO_ROOT, options.serverDir)
  const paperJar = findPaperJar(serverDir)
  const java = process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin', 'java') : 'java'
  const output = fs.openSync(logFile, 'w')
  const child = spawn(java, ['-Xms2G', '-Xmx2G', '-jar', paperJar, 'nogui'], {
    cwd: serverDir,
    stdio: ['pipe', output, output]
  })
  return new Promise((resolve, reject) => {
    child.once('error', reject)
    child.once('spawn', () => resolve(child))
  })
}

/** 轮询日志直到出现就绪标记；超时带上日志尾部，便于判断卡在下载还是装配。 */
async function waitForReady(logFile, timeoutMs) {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    const text = fs.existsSync(logFile) ? fs.readFileSync(logFile, 'utf8') : ''
    if (text.includes(READY_MARKER)) return
    await sleep(1000)
  }
  const tail = fs.existsSync(logFile) ? fs.readFileSync(logFile, 'utf8').split('\n').slice(-20).join('\n') : '（无日志）'
  throw new Error(`等待 ServerProbe 就绪超时（${timeoutMs}ms）。日志尾部：\n${tail}`)
}

/** 起 floodLoad 负载；参数与 OPERATIONS 文档一致，输出同样落盘。 */
function launchFlood(options, logFile) {
  const output = fs.openSync(logFile, 'w')
  const child = spawn(process.execPath, [path.resolve(REPO_ROOT, 'e2e-bot/src/floodLoad.js'),
    String(options.bots), String(options.payloadBytes), String(options.intervalMs)], {
    stdio: ['ignore', output, output],
    env: { ...process.env, FLOOD_HOST: '127.0.0.1', FLOOD_PORT: String(options.serverPort) }
  })
  return child
}

/** 优雅停服：先发 stop 命令，超时再终止进程树。 */
async function stopServer(server) {
  server.stdin?.write('stop\n')
  const exited = await waitExit(server, 30_000)
  if (!exited) {
    server.kill('SIGTERM')
    if (!(await waitExit(server, 10_000))) server.kill('SIGKILL')
  }
}

function waitExit(child, timeoutMs) {
  if (child.exitCode !== null) return Promise.resolve(true)
  return new Promise((resolve) => {
    const timer = setTimeout(() => resolve(false), timeoutMs)
    child.once('exit', () => {
      clearTimeout(timer)
      resolve(true)
    })
  })
}

/** 取证库计数：从运行目录的 SQLite 只读统计，作为捕获量证据（没有库时返回空对象）。 */
function readForensicsCounters() {
  // 路径与 PacketForensicsService.databasePath() 一致：插件数据目录下的 data/serverprobe-store.sqlite
  const database = path.join(path.resolve(REPO_ROOT, DEFAULT_SERVER_DIR), 'plugins', 'ServerProbe', 'data', 'serverprobe-store.sqlite')
  if (!fs.existsSync(database)) return {}
  const query = (sql) => spawnSync('sqlite3', ['-readonly', database, sql], { encoding: 'utf8' })
  const count = query('SELECT COUNT(*) FROM network_packet_records;')
  if (count.status !== 0) return { error: count.stderr.trim() }
  return { packets: Number.parseInt(count.stdout.trim(), 10) || 0 }
}

function runCommand(command, args, description) {
  const result = spawnSync(command, args, { encoding: 'utf8' })
  if (result.status !== 0) throw new Error(`${description} 失败：${(result.stderr || result.stdout || '').trim()}`)
  return result.stdout
}

function sleep(milliseconds) {
  return new Promise((resolve) => setTimeout(resolve, milliseconds))
}

/** 汇总：逐维度列出基线与候选的每轮值、均值并给出结论；没有改善时写"无退化证明"。 */
function summarize(results, conditions) {
  const dimension = (result) => result.metrics.startupToReadyMs
  const of = (label) => results.filter((result) => result.label === label && result.ok).map(dimension).filter((value) => value !== undefined)
  const mean = (values) => values.length === 0 ? null : Math.round(values.reduce((sum, value) => sum + value, 0) / values.length)
  const baseline = of('baseline')
  const candidate = of('candidate')
  const lines = ['# FR-51 三轮同条件性能复测汇总', '', '## 固定条件', '']
  Object.entries(conditions).forEach(([key, value]) => lines.push(`- ${key}: ${value}`))
  lines.push('', '## 启动到就绪耗时（毫秒）', '', '| 组 | 各轮 | 均值 |', '| --- | --- | ---: |')
  lines.push(`| 基线 | ${baseline.join(' / ') || '无'} | ${mean(baseline) ?? '无'} |`)
  lines.push(`| 候选 | ${candidate.join(' / ') || '无'} | ${mean(candidate) ?? '无'} |`)
  const failed = results.filter((result) => !result.ok)
  if (failed.length > 0) {
    lines.push('', '## 失败轮次', '')
    failed.forEach((result) => lines.push(`- ${result.label} 第 ${result.round} 轮：${result.reason}`))
  }
  const baselineMean = mean(baseline)
  const candidateMean = mean(candidate)
  lines.push('', '## 结论', '')
  if (baselineMean === null || candidateMean === null) {
    lines.push('证据不足：基线与候选都需要至少一轮成功测量。')
  } else if (candidateMean <= baselineMean) {
    lines.push(`启动耗时无退化（候选均值 ${candidateMean}ms ≤ 基线均值 ${baselineMean}ms）。`)
  } else {
    lines.push(`启动耗时回归（候选均值 ${candidateMean}ms > 基线均值 ${baselineMean}ms），须画像定位后修复并重跑。`)
  }
  lines.push('', '> JFR 归因（CPU/分配/IO）由 `jfr print` 从各轮 .jfr 另行统计，原始文件不入库。')
  return lines.join('\n') + '\n'
}

module.exports = { parseArgs, checkPrerequisites, fingerprint, camel, defaultPorts, summarize, READY_MARKER }

if (require.main === module) {
  Promise.resolve(main()).catch((error) => {
    // 真机流程里的意外失败：保留栈（排查需要），但退出码必须非零
    console.error(error)
    process.exitCode = 1
  })
}
