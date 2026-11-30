// Process-level graceful shutdown verification against a controlled HTTP LLM stub.
// Actuator shutdown endpoint is enabled ONLY on the child process command line for this experiment.
import assert from 'node:assert/strict'
import {createServer} from 'node:http'
import {spawn} from 'node:child_process'
import {mkdir, rm, writeFile, readdir} from 'node:fs/promises'
import {openSync, closeSync} from 'node:fs'
import {resolve} from 'node:path'
import {once} from 'node:events'

const root = resolve(import.meta.dirname, '..')
function arg(name, fallback) {
  const i = process.argv.indexOf(name)
  return i >= 0 && i + 1 < process.argv.length ? process.argv[i + 1] : fallback
}
const jar = resolve(root, arg('--jar', 'server/target/blind-talk-0.1.0.jar'))
const outDir = resolve(root, arg('--out-dir', '.data/reliability/shutdown-run'))
const resultFile = resolve(root, arg('--result', '.data/reliability/shutdown-result.json'))
const port = Number(arg('--port', '8190'))
const stubPort = Number(arg('--stub-port', '8894'))
const leaseMs = Number(arg('--lease-ms', '30000'))
const graceMs = Number(arg('--grace-ms', '3000'))

await rm(outDir, {recursive: true, force: true})
await mkdir(outDir, {recursive: true})

let javaHome = process.env.JAVA_HOME
if (!javaHome) {
  const entries = await readdir(resolve(root, '.data/p0'))
  const zulu = entries.find(n => n.startsWith('zulu'))
  if (!zulu) throw Error('JAVA_HOME not set and no zulu JDK found under .data/p0')
  javaHome = resolve(root, '.data/p0', zulu)
}
const javaExe = resolve(javaHome, 'bin/java.exe')
const dbPath = resolve(outDir, 'shutdown-h2').replaceAll('\\', '/')
const dbUrl = `jdbc:h2:file:${dbPath};MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_ON_EXIT=FALSE`

let hold = true
let llmCalls = 0
const held = []
const stub = createServer(async (req, res) => {
  const chunks = []
  for await (const c of req) chunks.push(c)
  llmCalls++
  const text = JSON.parse(Buffer.concat(chunks).toString('utf8')).messages.at(-1).content
  const c = JSON.parse(text.split('\n上次结构')[0])
  if (hold) {
    await new Promise(resolveHold => {
      held.push(resolveHold)
      req.on('close', resolveHold)
    })
  }
  if (!res.destroyed) {
    const body = JSON.stringify({
      choices: [{
        message: {
          content: JSON.stringify({
            findings: [{checkpoint: c.question.checkpoints[0], verdict: 'MISSING', quote: c.answer}],
            followupId: 'solution',
            feedback: '请说明解决方法'
          })
        }
      }]
    })
    res.writeHead(200, {'Content-Type': 'application/json'})
    res.end(body)
  }
})
stub.listen(stubPort, '127.0.0.1')
await once(stub, 'listening')

const base = `http://127.0.0.1:${port}`
let child = null
let epoch = 0
let token = null

async function api(path, body, status = 200, auth = token) {
  const r = await fetch(base + path, {
    method: body !== undefined ? 'POST' : 'GET',
    headers: {
      ...(auth ? {Authorization: 'Bearer ' + auth} : {}),
      ...(body !== undefined ? {'Content-Type': 'application/json'} : {})
    },
    body: body !== undefined ? JSON.stringify(body) : undefined,
    signal: AbortSignal.timeout(15000)
  })
  assert.equal(r.status, status, `${path} returned ${r.status}`)
  return r.headers.get('content-type')?.includes('application/json') ? r.json() : r.text()
}

async function until(fn, seconds = 90) {
  const deadline = Date.now() + seconds * 1000
  while (Date.now() < deadline) {
    const v = await fn()
    if (v) return v
    await new Promise(r => setTimeout(r, 150))
  }
  throw Error('deadline exceeded')
}

async function startBackend() {
  const logPath = resolve(outDir, `backend-${++epoch}.log`)
  const fd = openSync(logPath, 'w')
  child = spawn(javaExe, [
    '-jar', jar,
    '--spring.profiles.active=demo',
    `--server.port=${port}`,
    `--spring.datasource.url=${dbUrl}`,
    '--blind.ai-mode=remote',
    `--blind.llm-url=http://127.0.0.1:${stubPort}/chat`,
    '--blind.llm-key=fixture',
    '--blind.llm-model=fixture',
    `--blind.lease-ms=${leaseMs}`,
    `--blind.shutdown-grace-ms=${graceMs}`,
    '--blind.recovery-delay-ms=500',
    '--management.health.redis.enabled=false',
    '--management.endpoint.shutdown.access=unrestricted',
    '--management.endpoints.web.exposure.include=health,metrics,shutdown'
  ], {cwd: root, stdio: ['ignore', fd, fd], windowsHide: true})
  closeSync(fd)
  await until(async () => {
    if (child.exitCode !== null) throw Error(`backend exited early (${child.exitCode}); see ${logPath}`)
    try { return (await fetch(`${base}/actuator/health`)).ok } catch { return false }
  }, 60)
}

async function stopForce() {
  if (child && child.exitCode === null) {
    child.kill()
    await once(child, 'exit')
  }
  child = null
}

const report = {
  jar,
  leaseMs,
  graceMs,
  startedAt: new Date().toISOString()
}

try {
  await startBackend()
  const reg = await api('/api/auth/register', {username: 'sd_' + Date.now(), password: 'shutdown-password'})
  token = reg.token
  const session = await api('/api/sessions', {questionId: 'volatile-v1'})
  const job = await api(`/api/sessions/${session.id}/turns/${session.current_turn}/answers`, {
    requestId: crypto.randomUUID(),
    version: session.version,
    text: 'volatile 可以保证可见性但不能保证自增原子性'
  }, 202)

  // Wait until the stub is actively holding the LLM request.
  await until(() => llmCalls >= 1 && held.length >= 1, 20)
  const beforeShutdownJob = await api(`/api/jobs/${job.id}`)
  report.stateBeforeShutdown = {state: beforeShutdownJob.state, stage: beforeShutdownJob.stage, attempts: beforeShutdownJob.attempts}

  const shutdownStart = Date.now()
  const exitPromise = once(child, 'exit')
  const shutdownResp = await fetch(`${base}/actuator/shutdown`, {method: 'POST', signal: AbortSignal.timeout(15000)})
  report.shutdownHttpStatus = shutdownResp.status

  // Wait up to 45s for graceful exit; if stuck (old jar), record timeout and force kill.
  const exitResult = await Promise.race([
    exitPromise.then(([code]) => ({exited: true, code, ms: Date.now() - shutdownStart})),
    new Promise(r => setTimeout(() => r({exited: false, code: null, ms: Date.now() - shutdownStart}), 45000))
  ])
  report.shutdownExit = exitResult
  if (!exitResult.exited) {
    held.splice(0).forEach(fn => fn())
    await stopForce()
  } else {
    child = null
  }

  // Release stub and restart on the same H2 database.
  hold = false
  held.splice(0).forEach(fn => fn())
  const restartStart = Date.now()
  await startBackend()
  report.restartReadyMs = Date.now() - restartStart
  const afterRestartJob = await api(`/api/jobs/${job.id}`)
  report.stateRightAfterRestart = {
    state: afterRestartJob.state,
    wait_reason: afterRestartJob.wait_reason ?? null,
    attempts: afterRestartJob.attempts
  }

  const completed = await until(async () => {
    const j = await api(`/api/jobs/${job.id}`)
    if (j.state === 'FAILED') throw Error(`job failed: ${j.last_error}`)
    return j.state === 'COMPLETED' ? j : null
  }, 60)
  report.recoveryCompleteMs = Date.now() - restartStart
  report.finalJob = {
    state: completed.state,
    attempts: completed.attempts,
    claim_count: completed.claim_count,
    call_count: completed.call_count
  }

  const finalSession = await api(`/api/sessions/${session.id}`)
  assert.equal(finalSession.turns.length, 2, 'should advance exactly one next turn')
  report.nextTurns = finalSession.turns.length - 1
  const calls = await api(`/api/jobs/${job.id}/calls`)
  report.calls = calls.map(c => ({provider: c.provider, result: c.result, http_status: c.http_status}))
  report.stubRequests = llmCalls
  report.passed = true
} catch (e) {
  report.passed = false
  report.error = String(e.stack || e)
  process.exitCode = 1
} finally {
  hold = false
  held.splice(0).forEach(fn => fn())
  await stopForce()
  stub.closeAllConnections()
  stub.close()
  await mkdir(resolve(resultFile, '..'), {recursive: true})
  await writeFile(resultFile, JSON.stringify(report, null, 2))
  console.log(JSON.stringify(report, null, 2))
}
