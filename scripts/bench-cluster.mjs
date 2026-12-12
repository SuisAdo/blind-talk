// Run against the local compose stack and the selected prebuilt JAR.
import assert from 'node:assert/strict'
import {execFile, spawn} from 'node:child_process'
import {randomUUID} from 'node:crypto'
import {once} from 'node:events'
import {closeSync, openSync} from 'node:fs'
import {access, mkdir, writeFile} from 'node:fs/promises'
import {createServer} from 'node:http'
import {dirname, resolve} from 'node:path'
import {performance} from 'node:perf_hooks'

const root = resolve(import.meta.dirname, '..')
const defaults = {
  '--jar': 'server/target/blind-talk-0.1.0.jar',
  '--label': 'after',
  '--ports': '8188,8189',
  '--stub-port': '8896',
  '--duration-sec': '15',
  '--sessions': '12',
  '--readers': '24',
  '--out': undefined
}

function options(argv) {
  const args = {...defaults}
  const seen = new Set()
  for (let i = 0; i < argv.length; i += 2) {
    const [key, value] = argv.slice(i, i + 2)
    assert(Object.hasOwn(args, key) && !seen.has(key), `Unknown or repeated option: ${key}`)
    assert(value && !value.startsWith('--'), `Missing value for ${key}`)
    seen.add(key)
    args[key] = value
  }
  function integer(value, name, max = Number.MAX_SAFE_INTEGER) {
    const number = Number(value)
    assert(/^\d+$/.test(value) && Number.isSafeInteger(number) && number > 0 && number <= max,
      `Invalid value for ${name}: ${value}`)
    return number
  }
  const label = args['--label']
  assert(['before', 'after'].includes(label), '--label must be before or after')
  const ports = args['--ports'].split(',').map(value => integer(value, '--ports', 65535))
  const stubPort = integer(args['--stub-port'], '--stub-port', 65535)
  assert(ports.length === 2 && new Set([...ports, stubPort]).size === 3,
    'Provide two distinct backend ports and a separate stub port')
  const durationSec = Number(args['--duration-sec'])
  assert(Number.isFinite(durationSec) && durationSec > 0 && durationSec * 1000 <= 2_147_483_647,
    '--duration-sec must be positive and fit in a Node timer')
  return {
    jar: resolve(root, args['--jar']), label, ports, stubPort, durationSec,
    sessions: integer(args['--sessions'], '--sessions'),
    readers: integer(args['--readers'], '--readers'),
    out: resolve(root, args['--out'] ?? `.data/perf/${label}-result.json`)
  }
}

const config = options(process.argv.slice(2))
const runId = `${Date.now()}_${randomUUID().slice(0, 6)}`
const baseFor = port => `http://127.0.0.1:${port}`
const sleep = ms => new Promise(resolveSleep => setTimeout(resolveSleep, ms))
const interrupted = new AbortController()
const answer = 'volatile 保证可见性，不能保证 i++ 的原子性。两个线程都读到 5，再分别写回 6，导致一次更新丢失。'
const openDurationMs = 4000
const children = []
const held = new Set()
const blankStats = () => ({total: 0, ok: 0, err503: 0, held: 0})
let stubStats = blankStats()
let stubMode = 'normal'
let userIndex = 0
let mysqlContainerId

function stubJson(response, status, body) {
  response.writeHead(status, {'Content-Type': 'application/json'})
  response.end(JSON.stringify(body))
}

const stub = createServer(async (request, response) => {
  if (request.method !== 'POST' || request.url !== '/chat') {
    stubJson(response, 404, {error: 'Expected POST /chat'})
    return
  }
  const stats = stubStats
  const mode = stubMode
  stats.total++
  if (mode === 'error503') {
    request.resume()
    stats.err503++
    stubJson(response, 503, {error: 'benchmark upstream unavailable'})
    return
  }

  try {
    const chunks = []
    for await (const chunk of request) chunks.push(chunk)
    const {messages} = JSON.parse(Buffer.concat(chunks).toString('utf8'))
    // Providers appends a repair instruction on a new line after its compact JSON.
    const context = JSON.parse(messages.at(-1).content.split('\n', 1)[0])
    if (mode === 'hold' && stubMode === 'hold' && !response.destroyed) {
      stats.held++
      await new Promise(resolveHold => {
        function release() {
          held.delete(release)
          response.off('close', release)
          resolveHold()
        }
        held.add(release)
        response.once('close', release)
      })
    }
    if (response.destroyed) return
    await sleep(80)
    if (response.destroyed) return
    const diagnosis = {
      findings: [{checkpoint: context.question.checkpoints[0], verdict: 'MISSING', quote: context.answer}],
      followupId: 'solution',
      feedback: '请说明如何保证自增操作的原子性。'
    }
    stubJson(response, 200, {choices: [{message: {content: JSON.stringify(diagnosis)}}]})
    stats.ok++
  } catch (error) {
    if (!response.destroyed) stubJson(response, 400, {error: error.message})
  }
})

function releaseStub() {
  stubMode = 'normal'
  for (const release of held) release()
}

function docker(args) {
  return new Promise((resolveCommand, reject) => {
    execFile('docker', args, {cwd: root, windowsHide: true, timeout: 10000, signal: interrupted.signal},
      (error, stdout, stderr) => {
        if (error) {
          // Do not include the mysql command and its credentials in diagnostics.
          reject(Error(`docker ${args[0]} failed: ${stderr.trim() || error.code || error.name}`))
        } else resolveCommand(stdout.trim())
      })
  })
}

const mysqlVariables = [
  'Innodb_row_lock_waits', 'Innodb_row_lock_time', 'Innodb_row_lock_time_avg', 'Com_select', 'Questions'
]

async function mysqlStatus() {
  const names = mysqlVariables.map(name => `'${name}'`).join(',')
  const output = await docker(['exec', mysqlContainerId, 'mysql', '-ublindtalk', '-pblindtalk-local', '-N',
    '-e', `SHOW GLOBAL STATUS WHERE Variable_name IN (${names});`])
  const rows = new Map(output.split(/\r?\n/).map(line => line.trim().split(/\s+/)))
  return Object.fromEntries(mysqlVariables.map(name => {
    const value = Number(rows.get(name))
    assert(Number.isSafeInteger(value) && value >= 0, `Invalid MySQL status for ${name}`)
    return [name, value]
  }))
}

async function until(description, timeoutMs, check, intervalMs = 100) {
  const deadline = performance.now() + timeoutMs
  while (performance.now() < deadline) {
    interrupted.signal.throwIfAborted()
    const value = await check(Math.max(1, Math.ceil(deadline - performance.now())))
    if (value) return value
    await sleep(Math.min(intervalMs, Math.max(0, deadline - performance.now())))
  }
  throw Error(`Timed out after ${timeoutMs} ms waiting for ${description}`)
}

async function request(base, path, {token, body, method, timeoutMs = 5000} = {}) {
  const response = await fetch(base + path, {
    method: method ?? (body === undefined ? 'GET' : 'POST'),
    headers: {
      ...(token ? {Authorization: `Bearer ${token}`} : {}),
      ...(body === undefined ? {} : {'Content-Type': 'application/json'})
    },
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: AbortSignal.any([interrupted.signal, AbortSignal.timeout(timeoutMs)])
  })
  return {status: response.status, text: await response.text()}
}

async function api(base, path, {status = 200, ...options} = {}) {
  const response = await request(base, path, options)
  assert.equal(response.status, status, `${base}${path}: HTTP ${response.status}: ${response.text.slice(0, 240)}`)
  return JSON.parse(response.text)
}

async function javaExecutable() {
  if (process.env.JAVA_HOME) {
    const name = process.platform === 'win32' ? 'java.exe' : 'java'
    const executable = resolve(process.env.JAVA_HOME, 'bin', name)
    try {
      await access(executable)
      return executable
    } catch {
      console.warn(`JAVA_HOME has no bin/${name}; using java from PATH`)
    }
  }
  return 'java'
}

function startBackend(java, port) {
  const log = resolve(dirname(config.out), `${config.label}-${runId}-backend-${port}.log`)
  const fd = openSync(log, 'wx')
  const backend = {port, base: baseFor(port), log, outcome: null, error: null}
  try {
    backend.child = spawn(java, [
      '-jar', config.jar,
      '--spring.profiles.active=full',
      `--server.port=${port}`,
      '--spring.datasource.url=jdbc:mysql://127.0.0.1:3318/blindtalk?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC',
      '--spring.datasource.username=blindtalk',
      '--spring.datasource.password=blindtalk-local',
      '--spring.data.redis.host=127.0.0.1',
      '--spring.data.redis.port=6388',
      '--blind.redis-enabled=true',
      '--blind.mq-enabled=true',
      '--blind.mq-address=127.0.0.1:9888',
      '--blind.storage=local',
      '--blind.ai-mode=remote',
      `--blind.llm-url=${baseFor(config.stubPort)}/chat`,
      '--blind.llm-key=bench',
      '--blind.llm-model=bench',
      '--blind.lease-ms=30000',
      '--blind.shutdown-grace-ms=3000',
      '--blind.recovery-delay-ms=1000',
      '--blind.calls.llm-user=600',
      '--blind.calls.llm-global=1200',
      '--blind.daily-call-budget=2000',
      `--blind.circuit.open-duration-ms=${openDurationMs}`,
      '--blind.circuit.minimum-calls=4',
      '--blind.circuit.window-size=6',
      '--blind.circuit.half-open-probes=2',
      '--management.endpoints.web.exposure.include=health,metrics,shutdown',
      '--management.endpoint.shutdown.access=unrestricted'
    ], {cwd: root, stdio: ['ignore', fd, fd], windowsHide: true})
    backend.child.on('error', error => { backend.error = error })
    backend.closed = new Promise(resolveClose => {
      backend.child.once('close', (code, signal) => {
        backend.outcome = {code, signal}
        resolveClose(backend.outcome)
      })
    })
    children.push(backend)
  } finally {
    closeSync(fd)
  }
  return backend
}

async function ready(backend) {
  let lastStatus
  try {
    await until(`backend ${backend.port} health to return 200`, 90000, async remaining => {
      if (backend.error || backend.outcome) {
        throw Error(backend.error?.message ?? `Exited with ${JSON.stringify(backend.outcome)}`)
      }
      try {
        lastStatus = (await request(backend.base, '/actuator/health', {timeoutMs: Math.min(remaining, 1000)})).status
        return lastStatus === 200
      } catch {
        return false
      }
    }, 250)
  } catch (error) {
    throw Error(`${error.message} (last HTTP status: ${lastStatus ?? 'none'}). See ${backend.log}`, {cause: error})
  }
}

async function exitWithin(backend, timeoutMs) {
  let timer
  try {
    return await Promise.race([
      backend.closed,
      new Promise(resolveTimeout => { timer = setTimeout(() => resolveTimeout(null), timeoutMs) })
    ])
  } finally {
    clearTimeout(timer)
  }
}

async function forceStop(backend) {
  if (!backend.outcome && backend.child.pid && backend.child.exitCode === null && backend.child.signalCode === null) {
    backend.child.kill('SIGKILL')
  }
  assert(await exitWithin(backend, 5000), `Could not terminate Java process ${backend.child.pid}; see ${backend.log}`)
}

async function register(base) {
  const username = `bench_${config.label}_${runId}_${++userIndex}`
  const user = await api(base, '/api/auth/register', {body: {username, password: 'bench-local-password'}})
  assert(user.token, 'Registration did not return an access token')
  return user.token
}

const sessionPath = id => `/api/sessions/${id}`
const createSession = (base, token) => api(base, '/api/sessions', {token, body: {questionId: 'volatile-v1'}})
const readSession = (base, token, id) => api(base, sessionPath(id), {token})
const readJob = (base, token, id, timeoutMs) => api(base, `/api/jobs/${id}`, {token, timeoutMs})

function submit(base, token, session, text = answer) {
  return api(base, `${sessionPath(session.id)}/turns/${session.current_turn}/answers`, {
    token, status: 202, body: {requestId: randomUUID(), version: session.version, text}
  })
}

function completed(job) {
  assert(job.state !== 'FAILED', `Job ${job.id} failed: ${job.error_code ?? ''} ${job.last_error ?? ''}`)
  return job.state === 'COMPLETED'
}

function waitJob(base, token, id, timeoutMs) {
  return until(`job ${id} to complete`, timeoutMs, async remaining => {
    const job = await readJob(base, token, id, Math.min(5000, remaining))
    return completed(job) ? job : null
  })
}

function subscribe(base, token, id, onSnapshot) {
  const controller = new AbortController()
  const subscription = {first: null, error: null}
  const signal = AbortSignal.any([controller.signal, interrupted.signal])
  const done = (async () => {
    const response = await fetch(`${base}${sessionPath(id)}/events`, {
      headers: {Authorization: `Bearer ${token}`, Accept: 'text/event-stream'}, signal
    })
    if (response.status !== 200 || !response.headers.get('content-type')?.startsWith('text/event-stream')) {
      await response.body?.cancel()
      throw Error(`SSE subscription ${id} on ${base}: HTTP ${response.status} (${response.headers.get('content-type')})`)
    }
    const decoder = new TextDecoder()
    let buffer = ''
    let event = ''
    let data = []
    for await (const chunk of response.body) {
      buffer += decoder.decode(chunk, {stream: true})
      let newline
      while ((newline = buffer.indexOf('\n')) !== -1) {
        const line = buffer.slice(0, newline).replace(/\r$/, '')
        buffer = buffer.slice(newline + 1)
        if (line === '') {
          if (event === 'snapshot' && data.length) {
            const snapshot = JSON.parse(data.join('\n'))
            subscription.first ??= snapshot
            onSnapshot(snapshot)
          }
          event = ''
          data = []
        } else if (line.startsWith('event:')) {
          event = line.slice(6).replace(/^ /, '')
        } else if (line.startsWith('data:')) {
          data.push(line.slice(5).replace(/^ /, ''))
        }
      }
    }
    if (!signal.aborted) throw Error(`SSE stream for ${id} on ${base} closed unexpectedly`)
  })().catch(error => {
    if (!signal.aborted) subscription.error = error
  })
  subscription.closed = done
  subscription.stop = () => {
    controller.abort()
    return done
  }
  return subscription
}

function requireSnapshot(subscription) {
  if (subscription.error) throw subscription.error
  return subscription.first
}

async function metric(base, path) {
  const result = await request(base, `/actuator/metrics/${path}`)
  if (result.status === 404) return null
  assert.equal(result.status, 200, `Metric ${path} on ${base}: HTTP ${result.status}`)
  return JSON.parse(result.text)
}

function valueOf(metricData, statistic) {
  return metricData?.measurements?.find(entry => entry.statistic === statistic)?.value ?? null
}

const cacheBuckets = ['l1/hit', 'l2/hit', 'db/miss', 'negative_hit', 'stale_rejected']

function cacheBucket(values) {
  const normalized = values.map(value => value.toLowerCase().replaceAll('-', '_'))
  const explicit = cacheBuckets.find(bucket => normalized.includes(bucket) || normalized.includes(bucket.replace('/', '_')))
  if (explicit) return explicit
  return cacheBuckets.slice(0, 3).find(bucket => bucket.split('/').every(part => normalized.includes(part)))
}

async function cacheAccess(base) {
  const accessMetric = await metric(base, 'blind.cache.access')
  if (!accessMetric) return null
  const knownValues = new Set(cacheBuckets.flatMap(bucket => [bucket, bucket.replace('/', '_'), ...bucket.split('/')]))
  const dimensions = (accessMetric.availableTags ?? []).filter(({values}) =>
    values.some(value => knownValues.has(value.toLowerCase().replaceAll('-', '_'))))
  const combinations = dimensions.reduce((groups, {tag, values}) =>
    groups.flatMap(group => values.map(value => [...group, [tag, value]])), [[]])
  const counts = Object.fromEntries(cacheBuckets.map(bucket => [bucket, null]))
  for (const tags of combinations) {
    const bucket = cacheBucket(tags.map(([, value]) => value))
    if (!bucket) continue
    const filter = new URLSearchParams(tags.map(([tag, value]) => ['tag', `${tag}:${value}`]))
    const count = valueOf(await metric(base, `blind.cache.access?${filter}`), 'COUNT')
    if (count !== null) counts[bucket] = (counts[bucket] ?? 0) + count
  }
  return {total: valueOf(accessMetric, 'COUNT'), byTag: counts, availableTags: accessMetric.availableTags}
}

async function metrics(backend) {
  const {base, port} = backend
  const [connections, access, coalesced, invalidations] = await Promise.all([
    metric(base, 'hikaricp.connections.active'),
    cacheAccess(base),
    metric(base, 'blind.cache.singleflight.coalesced'),
    metric(base, 'blind.cache.invalidations')
  ])
  return {
    port, hikaricpConnectionsActive: valueOf(connections, 'VALUE'), access,
    singleflightCoalesced: valueOf(coalesced, 'COUNT'), invalidations: valueOf(invalidations, 'COUNT')
  }
}

function counterDelta(before, after) {
  return after == null ? null : after - (before ?? 0)
}

function cacheSummary(before, after) {
  const instances = after.map((end, i) => {
    const start = before[i]
    const delta = {
      accessTotal: counterDelta(start.access?.total, end.access?.total),
      accessByTag: Object.fromEntries(cacheBuckets.map(bucket =>
        [bucket, counterDelta(start.access?.byTag[bucket], end.access?.byTag[bucket])])),
      singleflightCoalesced: counterDelta(start.singleflightCoalesced, end.singleflightCoalesced),
      invalidations: counterDelta(start.invalidations, end.invalidations)
    }
    return {port: end.port, before: start, after: end, delta}
  })
  const sum = values => values.every(value => value === null) ? null : values.reduce((a, b) => a + (b ?? 0), 0)
  return {
    instances,
    accessTotalDelta: sum(instances.map(({delta}) => delta.accessTotal)),
    accessByTagDelta: Object.fromEntries(cacheBuckets.map(bucket =>
      [bucket, sum(instances.map(({delta}) => delta.accessByTag[bucket]))])),
    singleflightCoalescedDelta: sum(instances.map(({delta}) => delta.singleflightCoalesced)),
    invalidationsDelta: sum(instances.map(({delta}) => delta.invalidations))
  }
}

const round = number => Math.round(number * 100) / 100

function percentile(sorted, rank) {
  return sorted.length ? round(sorted[Math.ceil(sorted.length * rank) - 1]) : null
}

async function mixedLoad(backends, result) {
  const sessions = []
  const subscriptions = []
  const pending = new Map()
  const sessionLatencies = []
  const questionLatencies = []
  const submitLatencies = []
  const errors = {sessionReads: 0, questionReads: 0, writes: 0, sse: 0}
  const errorExamples = []
  const durationMs = config.durationSec * 1000
  // The Before JAR allows 30 writes per user per minute. Pace both labels equally
  // so throttling a writer does not remove it from the remainder of the test.
  const submitIntervalMs = Math.min(2000, durationMs / 30)
  let deadline = 0
  let sseSnapshotsReceived = 0
  let sseSnapshotsDuringLoad = 0

  function recordError(kind, error) {
    errors[kind]++
    if (errorExamples.length < 12) errorExamples.push({kind, message: error.message})
  }

  const running = () => !interrupted.signal.aborted && performance.now() < deadline

  async function reader(index) {
    let sessionIndex = index
    for (let step = index; running(); step++) {
      const {base} = backends[step % 2]
      const questions = step % 5 === 4
      const {token, current} = sessions[sessionIndex % sessions.length]
      if (!questions) sessionIndex++
      const started = performance.now()
      try {
        await api(base, questions ? '/api/questions' : sessionPath(current.id), {token})
        const latencies = questions ? questionLatencies : sessionLatencies
        latencies.push(performance.now() - started)
      } catch (error) {
        recordError(questions ? 'questionReads' : 'sessionReads', error)
      }
    }
  }

  async function writer(lane, index) {
    let step = index
    let nextSubmit = 0
    try {
      while (running()) {
        const {base} = backends[step++ % 2]
        const wait = nextSubmit - performance.now()
        if (wait > 0) await sleep(Math.min(wait, Math.max(0, deadline - performance.now())))
        if (!running()) break
        if (lane.current.status === 'COMPLETED') lane.current = await createSession(base, lane.token)
        if (!running()) break
        const previous = lane.current
        assert.equal(previous.status, 'WAITING', `Session ${previous.id} cannot accept an answer`)
        const started = performance.now()
        nextSubmit = started + submitIntervalMs
        const job = await submit(base, lane.token, previous)
        pending.set(job.id, {base, token: lane.token})
        submitLatencies.push(performance.now() - started)
        while (running()) {
          if (completed(await readJob(base, lane.token, job.id))) {
            pending.delete(job.id)
            break
          }
          await sleep(Math.min(150, Math.max(0, deadline - performance.now())))
        }
        while (running()) {
          const fresh = await readSession(base, lane.token, previous.id)
          if (fresh.version > previous.version && ['WAITING', 'COMPLETED'].includes(fresh.status)) {
            lane.current = fresh
            break
          }
          await sleep(Math.min(100, Math.max(0, deadline - performance.now())))
        }
      }
    } catch (error) {
      recordError('writes', error)
    }
  }

  const stopSubscriptions = () => Promise.all(subscriptions.map(subscription => subscription.stop()))
  let beforeMetrics, mysqlBefore, mysqlAfter, afterMetrics, elapsedMs, stopSseTimer
  try {
    for (let i = 0; i < config.sessions; i++) {
      const {base} = backends[i % 2]
      const token = await register(base)
      sessions.push({token, current: await createSession(base, token)})
    }
    for (const [i, {token, current}] of sessions.entries()) {
      const {base} = backends[i % 2]
      subscriptions.push(subscribe(base, token, current.id, () => {
        sseSnapshotsReceived++
        if (running()) sseSnapshotsDuringLoad++
      }))
    }
    await until('initial snapshots on all SSE connections', 15000, () =>
      subscriptions.map(requireSnapshot).every(Boolean))
    beforeMetrics = await Promise.all(backends.map(metrics))
    mysqlBefore = await mysqlStatus()
    const started = performance.now()
    deadline = started + durationMs
    stopSseTimer = setTimeout(stopSubscriptions, durationMs)
    await Promise.all([
      ...Array.from({length: config.readers}, (_, index) => reader(index)),
      ...sessions.map(writer)
    ])
    elapsedMs = performance.now() - started
  } finally {
    clearTimeout(stopSseTimer)
    await stopSubscriptions()
    for (const subscription of subscriptions) {
      if (subscription.error) recordError('sse', subscription.error)
    }
  }
  mysqlAfter = await mysqlStatus()
  afterMetrics = await Promise.all(backends.map(metrics))

  for (const latencies of [sessionLatencies, questionLatencies, submitLatencies]) latencies.sort((a, b) => a - b)
  Object.assign(result, {
    sessionReadCount: sessionLatencies.length,
    sessionReadQps: round(sessionLatencies.length / config.durationSec),
    sessionReadP50Ms: percentile(sessionLatencies, 0.5),
    sessionReadP95Ms: percentile(sessionLatencies, 0.95),
    sessionReadP99Ms: percentile(sessionLatencies, 0.99),
    questionReadCount: questionLatencies.length,
    questionReadQps: round(questionLatencies.length / config.durationSec),
    questionReadP95Ms: percentile(questionLatencies, 0.95),
    writeSubmitCount: submitLatencies.length,
    writeSubmitP95Ms: percentile(submitLatencies, 0.95),
    submitIntervalMs: round(submitIntervalMs),
    elapsedMsIncludingInFlight: round(elapsedMs),
    errors: {...errors, total: Object.values(errors).reduce((total, count) => total + count, 0)},
    errorExamples,
    sseSnapshotsReceived,
    sseSnapshotsDuringLoad,
    mysqlBefore,
    mysqlAfter,
    mysqlDelta: {
      rowLockWaitsDelta: mysqlAfter.Innodb_row_lock_waits - mysqlBefore.Innodb_row_lock_waits,
      rowLockTimeMsDelta: mysqlAfter.Innodb_row_lock_time - mysqlBefore.Innodb_row_lock_time,
      comSelectDelta: mysqlAfter.Com_select - mysqlBefore.Com_select,
      questionsDelta: mysqlAfter.Questions - mysqlBefore.Questions
    },
    cacheMetrics: cacheSummary(beforeMetrics, afterMetrics)
  })
  // Complete outstanding benchmark jobs before looking for the held worker in C.
  const drained = await Promise.allSettled(Array.from(pending, ([id, {base, token}]) => waitJob(base, token, id, 45000)))
  const failed = drained.filter(entry => entry.status === 'rejected').map(entry => entry.reason.message)
  assert.equal(failed.length, 0, `Mixed load jobs did not drain: ${failed.join('; ')}`)
  assert(sessionLatencies.length && questionLatencies.length && submitLatencies.length,
    'Mixed load requires successful session reads, question reads and answer submissions')
  assert.equal(errors.sse, 0, 'An SSE subscription failed during mixed load')
}

async function crossInstance([p1, p2], result) {
  const token = await register(p1.base)
  const session = await createSession(p1.base, token)
  assert.equal(session.version, 0)
  const warm = await readSession(p2.base, token, session.id)
  assert.equal(warm.version, 0, 'p2 should initially read version 0')
  const advanced = snapshot => snapshot.version >= 2 && snapshot.turns.length === 2
  let acceptSnapshot
  const subscription = subscribe(p2.base, token, session.id, snapshot => {
    if (advanced(snapshot)) acceptSnapshot?.(snapshot)
  })
  let timer
  try {
    const initial = await until('initial SSE snapshot on p2', 15000, () => requireSnapshot(subscription))
    assert.equal(initial.version, 0, 'p2 should initially stream version 0')
    const started = performance.now()
    const next = new Promise(resolveSnapshot => { acceptSnapshot = resolveSnapshot })
    const updated = Promise.race([
      next,
      subscription.closed.then(() => { throw subscription.error ?? Error('p2 SSE closed before it advanced') }),
      new Promise((_, reject) => {
        timer = setTimeout(() => reject(Error('p2 SSE did not advance within 15 seconds')), 15000)
      })
    ]).then(async snapshot => {
      const sseMs = round(performance.now() - started)
      const read = await readSession(p2.base, token, session.id)
      return {snapshot, sseMs, read}
    })
    const [job, {snapshot, sseMs, read}] = await Promise.all([submit(p1.base, token, session), updated])
    Object.assign(result, {sessionId: session.id, jobId: job.id, sseMs, sseVersion: snapshot.version,
      readVersion: read.version, readTurns: read.turns.length})
    assert(advanced(read), `Immediate p2 read returned version ${read.version} with ${read.turns.length} turns`)
  } finally {
    clearTimeout(timer)
    await subscription.stop()
  }
}

async function diagnosisActive(base) {
  // Older JARs name the DIAGNOSE stage's executor "blind-diagnose".
  for (const name of ['blind-diagnosis', 'blind-diagnose']) {
    const query = new URLSearchParams({tag: `name:${name}`})
    const count = valueOf(await metric(base, `executor.active?${query}`), 'VALUE')
    if (count !== null) return count
  }
  return null
}

async function takeover(backends, result) {
  const [{base}] = backends
  const token = await register(base)
  const session = await createSession(base, token)
  await until('both diagnosis executors to be idle', 15000, async () => {
    const active = await Promise.all(backends.map(backend => diagnosisActive(backend.base)))
    assert(active.every(count => count !== null), 'Diagnosis executor gauges are missing on one or both instances')
    return active.every(count => count === 0)
  })
  stubMode = 'hold'
  try {
    const job = await submit(base, token, session)
    result.jobId = job.id
    await until('an active LLM request held by the stub', 20000, () => held.size > 0)
    const victim = await until('a unique active diagnosis executor', 5000, async () => {
      const counts = await Promise.all(backends.map(backend => diagnosisActive(backend.base)))
      result.executorActive = Object.fromEntries(backends.map(({port}, i) => [port, counts[i]]))
      if (held.size !== 1 || counts.filter(count => count === 1).length !== 1 || !counts.includes(0)) return null
      return backends[counts.indexOf(1)]
    })
    const survivor = backends.find(backend => backend !== victim)
    Object.assign(result, {victimPort: victim.port, survivorPort: survivor.port})
    const started = performance.now()
    const shutdown = request(victim.base, '/actuator/shutdown', {method: 'POST', timeoutMs: 20000})
      .then(response => ({status: response.status}), error => ({error: error.message}))
    const outcome = await exitWithin(victim, 20000)
    if (!outcome) await forceStop(victim)
    result.shutdown = {forced: !outcome, ...victim.outcome, exitMs: round(performance.now() - started)}
    releaseStub()
    Object.assign(result.shutdown, await shutdown)
    const recovered = await waitJob(survivor.base, token, job.id, 45000)
    result.takeoverMs = round(performance.now() - started)
    result.finalJobState = recovered.state
    const final = await readSession(survivor.base, token, session.id)
    result.finalTurns = final.turns.length
    assert.equal(result.shutdown.status, 200, `Actuator shutdown failed: ${JSON.stringify(result.shutdown)}`)
    assert.equal(result.finalTurns, 2, 'The survivor must advance exactly one turn')
    return survivor
  } finally {
    releaseStub()
  }
}

async function tokenBucket(base, result) {
  const token = await register(base)
  const path = `/api/jobs/${randomUUID()}/retry`
  const status = async () => (await request(base, path, {token, method: 'POST'})).status
  result.statuses = []
  const started = performance.now()
  for (let i = 0; i < 35; i++) result.statuses.push(await status())
  result.burstMs = round(performance.now() - started)
  await sleep(2200)
  result.refillStatus = await status()
  assert.deepEqual(result.statuses, [...Array(30).fill(404), ...Array(5).fill(429)],
    'Token bucket must accept the first 30 requests and reject the next 5')
  assert.equal(result.refillStatus, 404, 'Token bucket must refill after 2.2 seconds')
}

async function circuitState(base, timeoutMs) {
  const health = await api(base, '/actuator/health', {timeoutMs})
  const state = health.components?.reliability?.details?.circuitLlm
  assert.equal(typeof state, 'string', 'Actuator health does not expose components.reliability.details.circuitLlm')
  return state
}

async function circuitBreaker(base, result) {
  result.initialState = await circuitState(base)
  assert.equal(result.initialState, 'CLOSED', 'The LLM circuit must start closed')
  const token = await register(base)
  const first = await createSession(base, token)
  const second = await createSession(base, token)
  const probe = await createSession(base, token)
  const extraProbe = await createSession(base, token)
  result.stubStatsBeforeReset = {...stubStats}
  stubMode = 'error503'
  stubStats = blankStats()
  try {
    await submit(base, token, first)
    await submit(base, token, second)
    const stateIs = state => async remaining => {
      result.lastState = await circuitState(base, Math.min(5000, remaining))
      return result.lastState === state
    }
    await until('LLM circuit to open after upstream HTTP 503s', 25000, stateIs('OPEN'), 50)
    const opened = performance.now()
    result.callsAtOpen = stubStats.err503
    assert(result.callsAtOpen >= 4, 'Expected at least four HTTP 503s before opening the LLM circuit')
    const {id} = await submit(base, token, probe)
    result.deferredJobId = id
    await sleep(2000)
    const waiting = await readJob(base, token, id)
    result.deferred = {state: waiting.state, wait_reason: waiting.wait_reason, attempts: waiting.attempts}
    result.callsWhileOpen = stubStats.err503 - result.callsAtOpen
    assert.deepEqual(result.deferred, {state: 'QUEUED', wait_reason: 'CIRCUIT_OPEN', attempts: 0},
      'A job submitted while OPEN must queue without consuming an attempt')
    assert.equal(result.callsWhileOpen, 0, 'The open circuit must prevent redundant LLM HTTP calls')

    releaseStub()
    await sleep(Math.max(0, opened + openDurationMs + 100 - performance.now()))
    if (await circuitState(base) !== 'CLOSED') {
      // Supply another job if outstanding retries and the deferred job have yet to close the circuit.
      result.extraProbeJobId = (await submit(base, token, extraProbe)).id
    }
    result.finalJobState = (await waitJob(base, token, id, 45000)).state
    await until('LLM circuit to close after successful probes', 10000, stateIs('CLOSED'))
    result.finalCircuitState = result.lastState
  } finally {
    releaseStub()
  }
}

async function scenario(result, name, run) {
  interrupted.signal.throwIfAborted()
  console.log(`Running ${name}`)
  try {
    const value = await run(result)
    result.passed = true
    return value
  } catch (error) {
    result.passed = false
    result.error = error.stack ?? String(error)
    console.error(`${name}: ${error.message}`)
  }
}

function onInterrupt(signal) {
  interrupted.abort(Error(`Interrupted by ${signal}`))
}

const onSigint = () => onInterrupt('SIGINT')
const onSigterm = () => onInterrupt('SIGTERM')
process.on('SIGINT', onSigint)
process.on('SIGTERM', onSigterm)

const report = {config, startedAt: new Date().toISOString(), backends: [], scenarios: {}}
const {scenarios} = report
try {
  await mkdir(dirname(config.out), {recursive: true})
  await access(config.jar).catch(error => { throw Error(`JAR unavailable: ${config.jar}`, {cause: error}) })
  mysqlContainerId = await docker(['compose', '-f', 'compose.yml', 'ps', '-q', 'mysql'])
  assert.match(mysqlContainerId, /^[a-f0-9]+$/, 'MySQL is not running in the local compose stack')
  await mysqlStatus()

  const listening = once(stub, 'listening')
  stub.listen(config.stubPort, '127.0.0.1')
  await listening
  const java = await javaExecutable()
  for (const port of config.ports) {
    const backend = startBackend(java, port)
    report.backends.push({port, log: backend.log})
  }
  await Promise.all(children.map(ready))

  await scenario(scenarios.A = {}, 'A mixed read/write load', result => mixedLoad(children, result))
  await scenario(scenarios.B = {}, 'B cross-instance SSE and cache consistency', result => crossInstance(children, result))
  const survivor = await scenario(scenarios.C = {}, 'C shutdown and takeover', result => takeover(children, result))
  if (config.label === 'after' && survivor) {
    const rate = scenarios.D = {tokenBucket: {}, circuitBreaker: {}}
    await scenario(rate.tokenBucket, 'D token bucket', result => tokenBucket(survivor.base, result))
    await scenario(rate.circuitBreaker, 'D LLM circuit breaker', result => circuitBreaker(survivor.base, result))
    rate.passed = rate.tokenBucket.passed && rate.circuitBreaker.passed
  } else {
    scenarios.D = {skipped: config.label === 'before' ? 'before label' : 'No verified survivor from scene C'}
  }
  interrupted.signal.throwIfAborted()
  report.passed = scenarios.A.passed && scenarios.B.passed && scenarios.C.passed &&
    (config.label === 'before' || scenarios.D.passed === true)
} catch (error) {
  report.passed = false
  report.error = error.stack ?? String(error)
  console.error(error.message)
} finally {
  releaseStub()
  const cleanup = children.map(forceStop)
  if (stub.listening) {
    cleanup.push(new Promise((resolveClose, reject) => {
      stub.close(error => error ? reject(error) : resolveClose())
      stub.closeAllConnections()
    }))
  }
  const cleanupResults = await Promise.allSettled(cleanup)
  const cleanupErrors = cleanupResults.filter(item => item.status === 'rejected').map(item => String(item.reason))
  if (cleanupErrors.length) {
    report.cleanupErrors = cleanupErrors
    report.passed = false
  }
  report.stubStats = stubStats
  report.finishedAt = new Date().toISOString()
  process.off('SIGINT', onSigint)
  process.off('SIGTERM', onSigterm)
  if (!report.passed) process.exitCode = 1
  await writeFile(config.out, `${JSON.stringify(report, null, 2)}\n`)
  console.log(JSON.stringify({
    label: config.label, passed: report.passed, out: config.out,
    scenarios: Object.fromEntries(Object.entries(scenarios).map(([key, value]) => [key, value.skipped ?? value.passed ?? false])),
    sessionReadQps: scenarios.A?.sessionReadQps, sessionReadP95Ms: scenarios.A?.sessionReadP95Ms,
    questionReadQps: scenarios.A?.questionReadQps, writeSubmitCount: scenarios.A?.writeSubmitCount,
    errors: scenarios.A?.errors?.total, sseSnapshotsReceived: scenarios.A?.sseSnapshotsReceived,
    rowLockWaitsDelta: scenarios.A?.mysqlDelta?.rowLockWaitsDelta, takeoverMs: scenarios.C?.takeoverMs,
    shutdownForced: scenarios.C?.shutdown?.forced
  }, null, 2))
}
