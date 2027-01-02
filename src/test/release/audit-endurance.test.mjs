import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { test } from 'node:test'
import { gzipSync } from 'node:zlib'

function check(t, files) {
    const dir = mkdtempSync(join(tmpdir(), 'qraft-audit-'))
    t.after(() => rmSync(dir, { recursive: true, force: true }))
    writeFileSync(join(dir, 'stage.json'), JSON.stringify({ workers: 2, sha256: 'abc' }))
    for (const [name, content] of Object.entries(files)) {
        mkdirSync(join(dir, name, '..'), { recursive: true })
        writeFileSync(join(dir, name), content)
    }
    const result = spawnSync(process.execPath, [join(import.meta.dirname, 'audit-endurance.mjs'), dir],
        { encoding: 'utf8' })
    assert.equal(result.status, 1, result.stderr)
    return result.stdout + result.stderr
}

test('a passing Maven footer alone cannot pass an endurance stage', t => {
    const output = check(t, { 'maven.log': '[INFO] BUILD SUCCESS\n' })
    assert.match(output, /missing console events/)
})

test('a stack frame in a helper log fails even at INFO', t => {
    const output = check(t, { 'helper.log': 'INFO started\n    at example.Helper.run(Helper.java:44)\n' })
    assert.match(output, /Helper.java:44/)
    assert.match(output, /unattributed error/)
})

test('audit decompresses rolled logs and detects lost rolls', t => {
    const output = check(t, { 'files-server1/archive/qraft-server.2027-01-02.1.log.gz': gzipSync('event\n') })
    assert.match(output, /missing archive/)
})

test('a repeated latency line cannot stand in for a missing operation', t => {
    const line = 'Capacity window-1-worker-0 write count=512 p50us=10 p95us=20 p99us=30\n'
    assert.match(check(t, { 'maven.log': line.repeat(2) }), /duplicate latency/)
})
