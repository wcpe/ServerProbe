'use strict'

const assert = require('node:assert/strict')
const test = require('node:test')
const { camel, parseArgs, summarize } = require('../src/perfRerun')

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

test('汇总在有回归时给回归结论，无回归时给无退化证明', () => {
  const conditions = { bots: 5 }
  const round = (label, round, startup, ok = true) => ({
    label, round, ok, reason: ok ? '' : '起服失败', conditions, metrics: ok ? { startupToReadyMs: startup } : {}
  })
  const improved = summarize([round('baseline', 1, 1000), round('candidate', 1, 800)], conditions)
  assert.match(improved, /无退化/)
  const regressed = summarize([round('baseline', 1, 800), round('candidate', 1, 1000)], conditions)
  assert.match(regressed, /回归/)
  const failed = summarize([round('baseline', 1, 800), round('candidate', 1, 0, false)], conditions)
  assert.match(failed, /失败轮次/)
  assert.match(failed, /证据不足/)
})
