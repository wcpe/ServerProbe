'use strict'

/**
 * FR-51 性能基准负载发生器：N 个 bot 持续发送白名单 Plugin Message，制造取证稳态负载。
 *
 * 复跑方式：cd e2e-bot && node src/floodLoad.js [bots=5] [payloadBytes=1024] [intervalMs=50]
 * 目标服务器由环境变量 FLOOD_HOST/FLOOD_PORT 指定（默认 127.0.0.1:25641）；
 * 测量结果（JFR/日志）属当轮证据，一律不入库。
 */
const mineflayer = require('mineflayer')

const HOST = process.env.FLOOD_HOST || '127.0.0.1'
const PORT = parseInt(process.env.FLOOD_PORT || '25641', 10)
const CHANNEL = 'serverprobe:test'
const BOTS = parseInt(process.argv[2] || '5', 10)
const PAYLOAD_BYTES = parseInt(process.argv[3] || '1024', 10)
const INTERVAL_MS = parseInt(process.argv[4] || '50', 10)

let connected = 0
for (let index = 0; index < BOTS; index += 1) {
  const bot = mineflayer.createBot({ host: HOST, port: PORT, username: `flood${index}`, version: '1.20.1' })
  bot.once('spawn', () => {
    connected += 1
    console.log(`bot${index} spawned (${connected}/${BOTS})`)
    setInterval(() => {
      try {
        bot._client.write('custom_payload', { channel: CHANNEL, data: Buffer.alloc(PAYLOAD_BYTES, index) })
      } catch (error) { /* 连接抖动时丢弃本轮，不影响负载形态 */ }
    }, INTERVAL_MS)
  })
  bot.on('error', (error) => console.log(`bot${index} error: ${error.message}`))
}
