// Exercise the release checks without changing a retained Jenkins build.
import { createHash } from 'node:crypto'
import { execFileSync, spawnSync } from 'node:child_process'
import { mkdirSync, mkdtempSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { test } from 'node:test'
import assert from 'node:assert/strict'

const hash = bytes => createHash('sha256').update(bytes).digest('hex')
const git = (...args) => execFileSync('git', args)
const revision = git('rev-parse', 'HEAD').toString().trim()
const source = path => hash(git('show', revision + ':' + path))
const inputs = Object.fromEntries(['pom.xml', 'docker/Dockerfile', 'src/main/ui/package-lock.json']
  .map(path => [path, source(path)]))
const jar = 'test package'
const image = 'test image archive'
const imageId = 'sha256:' + hash('test image')
const success = '[INFO] BUILD SUCCESS\n'
const dockerLog = 'Runtime image ID ' + imageId + '\n' + hash(jar) + '  /app/qraft.jar\n' + success
const manifest = {
  revision, build: '42', inputs, imageId, imageArchiveSha256: hash(image), buildLogSha256: hash(success), dockerLogSha256: hash(dockerLog),
  files: {
    '/app/qraft.jar': hash(jar), '/docker-entrypoint.sh': source('docker/docker-entrypoint.sh'),
    '/usr/share/doc/qraft/LICENSE': source('LICENSE'), '/usr/share/doc/qraft/NOTICE': source('NOTICE')
  }
}
const data = JSON.stringify(manifest)
const files = {
  'console.log': 'Checking out Revision ' + revision + "\n  manifestSha256: '" + hash(data) + "',\nFinished: SUCCESS\n",
  'archive/logs/candidate.json': data,
  'archive/logs/qraft-default-2027-01-01_00-00-00-42.log': success,
  'archive/logs/qraft-docker-2027-01-01_00-01-00-42.log': dockerLog,
  'archive/target/qraft-runtime.tar': image,
  'archive/target/qraft.jar': jar
}
mkdirSync('target', { recursive: true })
const root = mkdtempSync('target/archive-test-')
function check(overrides = {}, expected = revision) {
  const build = join(mkdtempSync(join(root, 'case-')), 'Qraft-42')
  for (const dir of ['logs', 'target']) mkdirSync(join(build, 'archive', dir), { recursive: true })
  for (const [path, value] of Object.entries({ ...files, ...overrides })) writeFileSync(join(build, path), value)
  return spawnSync(process.execPath, ['src/test/release/verify-archive.mjs', build, expected],
    { encoding: 'utf8', timeout: 30000, windowsHide: true })
}
test('matching archive and checkout pass', () => {
  const result = check()
  assert.equal(result.status, 0, result.stderr)
  assert.equal(JSON.parse(result.stdout).jar, hash(jar))
  assert.equal(JSON.parse(result.stdout).imageArchiveSha256, hash(image))
})
for (const [reason, changes, expected] of [
  ['image archive digest', { 'archive/target/qraft-runtime.tar': 'wrong package' }],
  ['JAR digest', { 'archive/target/qraft.jar': 'replaced' }],
  ['manifest digest', { 'archive/logs/candidate.json': data + '\n' }],
  ['Docker log digest', { 'archive/logs/qraft-docker-2027-01-01_00-01-00-42.log': success }],
  ['exactly one default log', { 'archive/logs/qraft-default-2027-01-01_00-02-00-42.log': success }],
  ['build result', { 'console.log': files['console.log'].replace('SUCCESS', 'FAILURE') }],
  ['revision', {}, '0'.repeat(40)]
]) {
  test('reject ' + reason, () => {
    const result = check(changes, expected)
    assert.equal(result.status, 1)
    assert.match(result.stderr, new RegExp(reason))
  })
}
