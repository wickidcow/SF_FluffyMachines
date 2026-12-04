'use strict'

// Real loopback wire input. No synthetic Bukkit event, account credentials, or server-state injection.
const path = require('node:path')
const fs = require('node:fs')
const { createRequire } = require('node:module')
const readline = require('node:readline')
const [portText, version, dependencyDirectory, receiptPath] = process.argv.slice(2)
const port = Number(portText)
if (!Number.isInteger(port) || port < 1 || port > 65535 || version !== '1.21.11') throw new Error('Unreviewed loopback protocol')
const locked = createRequire(path.resolve(dependencyDirectory, 'package.json'))
const protocol = locked('minecraft-protocol')
if (locked('minecraft-protocol/package.json').version !== '1.68.0' || locked('minecraft-data/package.json').version !== '3.119.0') throw new Error('Unexpected pinned client package')
const data = locked('minecraft-data')(version)
if (!data || data.version.minecraftVersion !== version || data.version.version !== 774) throw new Error('Exact wire data absent')
const allowed = new Set(['DollyPrimary', 'DollySecondary', 'DollyRich'])
const clients = new Map()
const closing = new Set()
let failed = false
let stopping = false
let ordinal = 0

function emit (kind, name, detail = {}) {
  const row = { ordinal: ++ordinal, kind, name, ...detail }
  fs.appendFileSync(receiptPath, JSON.stringify(row) + '\n')
  console.log(JSON.stringify(row))
}
function inventory (name, packet, slot, item) {
  emit('inventory', name, { packet, slot, item_id: item?.itemId ?? null, amount: item?.itemCount ?? 0 })
}
function connect (name) {
  if (!allowed.has(name) || clients.has(name) || stopping) throw new Error('Unexpected client')
  const c = protocol.createClient({ host: '127.0.0.1', port, username: name, version, auth: 'offline', disableChatSigning: true, clientSettings: { viewDistance: 2, enableServerListing: false } })
  let initialPositionChunk = null
  const receivedChunks = new Set()
  let terrainLoadedSent = false
  function acknowledgeTerrain () {
    // Paper132's Moonrise sender emits ordinary chunks without batch wrappers.
    // Acknowledge only after the actual initial-position chunk arrived.
    if (!terrainLoadedSent && initialPositionChunk && receivedChunks.has(initialPositionChunk.join(','))) {
      terrainLoadedSent = true
      c.write('player_loaded', {})
      emit('terrain_loaded', name, { chunks_received: receivedChunks.size, initial_position_chunk: initialPositionChunk })
    }
  }
  clients.set(name, c)
  c.on('login', () => emit('login', name))
  c.on('position', packet => { c.write('teleport_confirm', { teleportId: packet.teleportId }); initialPositionChunk ??= [Math.floor(packet.x / 16), Math.floor(packet.z / 16)]; emit('position_ack', name, { teleport_id: packet.teleportId, x: packet.x, y: packet.y, z: packet.z }); acknowledgeTerrain() })
  c.on('map_chunk', packet => { receivedChunks.add([packet.x, packet.z].join(',')); emit('chunk_received', name, { x: packet.x, z: packet.z }); acknowledgeTerrain() })
  c.on('chunk_batch_finished', packet => {
    c.write('chunk_batch_received', { chunksPerTick: 16 })
    emit('chunk_batch_ack', name, { batch_size: packet.batchSize, chunks_received: receivedChunks.size })
    acknowledgeTerrain()
  })
  c.on('set_player_inventory', p => inventory(name, 'set_player_inventory', p.slotId, p.contents))
  c.on('set_slot', p => { if (p.windowId === 0 || p.windowId === -2) inventory(name, 'set_slot_' + p.windowId, p.slot, p.item) })
  c.on('window_items', p => { if (p.windowId === 0) p.items.forEach((item, slot) => inventory(name, 'window_items', slot, item)) })
  c.on('system_chat', packet => emit('system_chat', name, { content: JSON.stringify(packet.content, (_, value) => typeof value === 'bigint' ? value.toString() : value) }))
  c.on('error', error => { failed = true; emit('error', name, { detail: String(error) }) })
  c.on('kick_disconnect', packet => { failed = true; emit('kick', name, { detail: JSON.stringify(packet) }) })
  c.on('end', reason => { if (!closing.has(name)) { failed = true; emit('unexpected_end', name, { detail: String(reason) }) } else emit('end', name) })
}
function click (name, request) {
  if (!clients.has(name) || closing.has(name) || ![0, 1].includes(request.hand) || ![1, 3].includes(request.direction)) throw new Error('Unexpected click request')
  if (!Array.isArray(request.location) || request.location.length !== 3 || !request.location.every(Number.isInteger)) throw new Error('Invalid bounded position')
  const [x, y, z] = request.location
  if (x < 64 || x > 97 || y < 3 || y > 4 || z < 64 || z > 68) throw new Error('Click leaves disposable fixture bounds')
  const c = clients.get(name)
  const sequence = request.sequence
  if (!Number.isInteger(sequence) || sequence < 1 || sequence > 10) throw new Error('Invalid finite interaction sequence')
  c.write('block_place', { hand: request.hand, location: { x, y, z }, direction: request.direction, cursorX: request.cursor[0], cursorY: request.cursor[1], cursorZ: request.cursor[2], insideBlock: false, worldBorderHit: false, sequence })
  emit('click', name, { hand: request.hand, location: request.location, direction: request.direction, sequence })
}
function close (name) {
  if (!clients.has(name) || closing.has(name)) throw new Error('Unexpected client close')
  closing.add(name); clients.get(name).end('Dolly disposable lifecycle fixture complete')
}
function stop () {
  if (stopping) return
  stopping = true
  for (const name of clients.keys()) if (!closing.has(name)) close(name)
  setTimeout(() => process.exit(failed ? 1 : 0), 750)
}
const input = readline.createInterface({ input: process.stdin })
input.on('line', line => {
  try { const c = JSON.parse(line); if (c.action === 'connect') connect(c.name); else if (c.action === 'click') click(c.name, c); else if (c.action === 'close') close(c.name); else if (c.action === 'stop') stop(); else throw new Error('Unknown control command') } catch (error) { failed = true; emit('error', 'controller', { detail: String(error) }); stop() }
})
input.on('close', () => { if (!stopping) { failed = true; stop() } })
process.on('SIGTERM', () => { failed = true; stop() })
process.on('SIGINT', () => { failed = true; stop() })
emit('ready', version, { dependency: 'minecraft-protocol@1.68.0', data: 'minecraft-data@3.119.0', protocol: 774 })
