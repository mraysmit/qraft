import { readFileSync, readdirSync, createReadStream, statSync } from 'node:fs'
import { createGunzip } from 'node:zlib'
import { createInterface } from 'node:readline'
import { join } from 'node:path'
import assert from 'node:assert/strict'

// The dedicated workload injects no faults. Read every stream, including helper logs and compressed rolls.
const dir = process.argv[2]
const stage = JSON.parse(readFileSync(join(dir, 'stage.json'), 'utf8'))
const results = { files: 0, bytes: 0, lines: 0, windows: 0, cycles: 0, requests: 0, resourceSamples: 0, errors: 0 }
const alarms = []
const events = Object.fromEntries(['server1', 'server2', 'server3'].map(s => [s, { console: 0, log: 0, json: 0 }]))
results.events = events
const rolled = new Map()
const stopped = new Set(), saved = new Set()
let shutdowns = 0, verified = false, passed = false, complete = false, prev, sequence = 0, seen = new Set()
const voters = new Map(), latencies = {}, rates = []
const first = {}, last = {}, ranges = {}

const danger = /numLogsCapturedBeforeOtelInstall|\b(?:ERROR|FATAL|PANIC|SIGSEGV|SIGABRT|OutOfMemoryError)\b|(?:^|\s)level=(?:error|fatal)|(^|\s)err=|Exception in thread|^\s*(?:at\s+\S+\([^)]*\)|Caused by:|Suppressed:|\.\.\. \d+ (?:more|common frames)|(?:[\w$]+\.)+[\w$]*(?:Exception|Error|Throwable)(?:$|:)|Traceback \(most recent call last\))|"(?:stack_trace|exception)"\s*:|[a-zA-Z]+Exception:|^\[ERROR\]/i

for (const file of readdirSync(dir, { recursive: true })) {
    const path = join(dir, file), st = statSync(path)
    if (!st.isFile())
        continue
    assert(!/(\.dump(stream)?$|(?:hs_err|replay)_pid)/.test(file), 'crash diagnostics ' + file)
    results.bytes += st.size
    results.files++
    const name = file.replaceAll('\\', '/')
    const live = /^(server[123])\.log$/.exec(name)
    const app = /^files-(server[123])\/(?:archive\/)?qraft-server(?:\.(\d{4}-\d\d-\d\d)\.(\d+))?\.(log|json)(?:\.gz)?$/.exec(name)
    if (name.includes('/archive/') && name.endsWith('.gz')) {
        assert(app && app[2], 'unrecognised roll ' + file)
        const key = app[1] + '-' + app[2] + '.' + app[4]
        if (!rolled.has(key))
            rolled.set(key, [])
        rolled.get(key).push(+app[3])
    }
    const raw = createReadStream(path)
    const stream = file.endsWith('.gz') ? raw.pipe(createGunzip()) : raw
    let n = 0
    for await (const line of createInterface({ input: stream, crlfDelay: Infinity })) {
        n++
        results.lines++
        if (live || app) {
            if (app && app[4] === 'json') {
                assert(line.startsWith('{"@timestamp":'), 'missing JSON header ' + file + ':' + n)
                events[app[1]].json++
            }
            else if (/^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d\.\d+ \[/.test(line)) {
                if (live)
                    events[live[1]].console++
                else
                    events[app[1]].log++
            }
        }
        if (danger.test(line)) {
            if (alarms.length < 4)
                alarms.push([file, n, line.slice(0, 200)])
            results.errors++
        }
        if (line.includes('Graceful shutdown completed')) {
            if (/^server[123]\.log$/.test(file)) {
                shutdowns++
                stopped.add(file)
            }
            if (file.startsWith('files-server') && /qraft-server\.(?:json|log)$/.test(file))
                saved.add(file)
        }
        if (file !== 'maven.log')
            continue
        if (line.includes('Docker image built successfully') || line.includes('Building Docker image via'))
            throw Error('unexpected tag change')
        if (line.includes('Endurance package=' + stage.sha256 + ' voters='))
            verified = true
        if (line.includes('[INFO] BUILD SUCCESS'))
            complete = true
        if (line.match(/^\[INFO\] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0\s*$/))
            passed = true
        let m = line.match(/Endurance window=(\d+) workers=(\d+) cycles=(\d+) requests=(\d+) requestsPerSecond=([\d.]+)/)
        if (m) {
            assert.equal(++results.windows, +m[1])
            assert.equal(+m[2], stage.workers)
            assert.equal(+m[3], 512 * stage.workers)
            assert(+m[4] >= +m[3] * 4)
            results.cycles += +m[3]
            results.requests += +m[4]
            rates.push(+m[5])
            assert.equal(seen.size, 4 * stage.workers)
            seen.clear()
        }
        m = line.match(/Capacity window-(\d+)-worker-(\d+) (write|read|watch|renew) count=(\d+) p50us=(\d+) p95us=(\d+) p99us=(\d+)/)
        if (m) {
            assert.equal(+m[1], results.windows + 1)
            assert(+m[2] < stage.workers)
            assert(+m[4] >= 512)
            const op = m[3]
            latencies[op] ??= []
            latencies[op].push(+m[7])
            const key = m[2] + '-' + op
            assert(!seen.has(key), 'duplicate latency ' + key)
            seen.add(key)
        }
        m = line.match(/Endurance sample window=(\d+) server=(\S+) state=(\{.+\}) resources=threads=(\d+) descriptors=(\d+)/)
        if (m) {
            const state = JSON.parse(m[3]), node = state.nodeId
            assert.equal(+m[1], results.windows)
            assert.equal(state.fenced, false)
            assert.equal(state.removed, false)
            assert(node && state.serverId)
            if (results.windows === 0)
                voters.set(node, state.serverId)
            assert.equal(voters.get(node), state.serverId)
            if (last[node]) {
                assert.equal(last[node].window + 1, +m[1])
                assert(state.lastApplied >= last[node].applied)
            }
            prev = { window: +m[1], applied: state.lastApplied, snapshot: state.snapshotLastIndex, term: state.term, threads: +m[4], fd: +m[5], storage: state.storageBytes }
            first[node] ??= prev
            last[node] = prev
            const range = ranges[node] ??= {}
            for (const key of ['threads', 'fd', 'storage'])
                range[key] = Math.max(range[key] || 0, prev[key])
            results.resourceSamples++
            sequence = 0
        }
        else if (prev && line.includes('/app/data/raft.log'))
            prev.wal = parseInt(line)
        else if (prev && line.includes('/app/data/snapshot.dat'))
            prev.snapshotBytes = parseInt(line)
        else if (prev && /\bEU\b.+\bOU\b.+\bFGC\b/.test(line))
            sequence = line.trim().split(/\s+/)
        else if (Array.isArray(sequence)) {
            const cols = line.trim().split(/\s+/)
            prev.oldKiB = Number(cols[sequence.indexOf('OU')])
            prev.fullGC = Number(cols[sequence.indexOf('FGC')])
            assert(Number.isFinite(prev.oldKiB) && Number.isFinite(prev.fullGC))
            sequence = 0
            prev = null
        }
    }
}

const stats = arr => {
    arr.sort((a, b) => a - b)
    return [arr[0], arr[Math.floor((arr.length - 1) / 2)], arr[arr.length - 1]]
}
console.log(JSON.stringify({ results, alarms, shutdowns, first, last, ranges, rateMinMedianMax: stats(rates),
    p99usMinMedianMax: Object.fromEntries(Object.entries(latencies).map(([k, v]) => [k, stats(v)])) }, null, 2))
assert.equal(results.errors, 0, 'unattributed error')
for (const [key, indices] of rolled)
    indices.sort((a, b) => a - b).forEach((n, i) => assert.equal(n, i, key + ' missing archive'))
for (const [node, v] of Object.entries(events)) {
    assert(v.console > 0, node + ' missing console events')
    assert.equal(v.log, v.console, node + ' text event count')
    assert.equal(v.json, v.console, node + ' JSON event count')
}
assert.equal(shutdowns, 3)
assert.equal(stopped.size, 3)
assert.equal(saved.size, 6)
assert(verified && passed && complete)
assert(readdirSync(dir).some(file => /^qraft-maven-tests-.*\.log$/.test(file)), 'missing application log')
assert(readdirSync(join(dir, 'surefire-reports')).some(file => file.endsWith('DockerEnduranceTest.xml')), 'missing Surefire report')
assert.equal(voters.size, 3)
assert.equal(new Set(voters.values()).size, 3)
assert(results.windows > 0)
assert.equal(results.resourceSamples, 3 * (results.windows + 1))
for (const node of voters.keys())
    assert(last[node].snapshot > first[node].snapshot)
