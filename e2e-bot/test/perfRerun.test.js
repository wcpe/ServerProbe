'use strict'

const assert = require('node:assert/strict')
const test = require('node:test')
const { camel, parseArgs, parsePorts, isCurrentStartup, analyzeStartup } = require('../src/perfRerun')

test('参数解析支持 --key value、--key=value 与 --dry-run', () => {
  const options = parseArgs(['--rounds', '2', '--bots=10', '--output', '.tmp/x', '--dry-run'])
  assert.equal(options.rounds, 2)
  assert.equal(options.bots, 10)
  assert.equal(options.output, '.tmp/x')
  assert.equal(options.dryRun, true)
})

test('未知参数与非法数值直接报错，不静默用默认值', () => {
  assert.throws(() => parseArgs(['--bogus', '1']), /无法识别的参数/)
  assert.throws(() => parseArgs(['--rounds', '0']), /必须是正整数/)
  assert.throws(() => parseArgs(['--bots']), /缺少取值/)
})

test('缺少取值的字符串参数同样报错', () => {
  assert.throws(() => parseArgs(['--output']), /缺少取值/)
  assert.equal(camel('payload-bytes'), 'payloadBytes')
})

test('启动耗时用成功轮次计算均值，同值不算回归，缺少测量时保留失败轮次', () => {
  const baseline = { label: 'baseline', ok: true, metrics: { startupToReadyMs: 900 } }
  const candidate = (startupToReadyMs) => ({ label: 'candidate', ok: true, metrics: { startupToReadyMs } })
  const failed = { label: 'candidate', round: 2, ok: false, reason: '起服失败', metrics: {} }
  const improved = analyzeStartup([baseline, candidate(700), failed, candidate(900)])
  assert.equal(improved.verdict, 'no-regression')
  assert.equal(improved.candidateMean, 800)
  assert.deepEqual(improved.failed, [failed])
  assert.equal(analyzeStartup([baseline, candidate(900)]).verdict, 'no-regression')
  assert.equal(analyzeStartup([baseline, candidate(1000)]).verdict, 'regression')
  assert.equal(analyzeStartup([baseline, failed]).verdict, 'insufficient')
})

test('从指定目录配置的 mcp 节点取端口，显式端口优先', () => {
  const options = parseArgs(['--server-dir', 'paper', '--server-port', '25598'], (directory) => {
    assert.equal(directory, 'paper')
    return parsePorts('server-port=25577', 'metrics: { port: 9000 }\nmcp: { port: 19881 }')
  })
  assert.equal(options.serverPort, 25598)
  assert.equal(options.mcpPort, 19881)
  assert.equal(parsePorts('server-port=25577', '').serverPort, 25577)
})

test('就绪要求本轮 JVM 产生含 ACTIVE 的启动画像', () => {
  const ready = { jvmStartTimeMs: 123, phaseTimings: [{ phase: 'ACTIVE' }] }
  assert.equal(isCurrentStartup(ready, 124), false)
  assert.equal(isCurrentStartup({ ...ready, phaseTimings: [{ phase: 'ENABLE' }] }, 123), false)
  assert.equal(isCurrentStartup({}, 123), false)
  assert.equal(isCurrentStartup(ready, 123), true)
})
