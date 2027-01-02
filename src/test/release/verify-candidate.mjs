// Run from a clean candidate checkout after the package and Docker checks.
// The source tree and image must still be the ones that produced those logs.
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { createReadStream, readFileSync, writeFileSync } from 'node:fs'

const [, , buildLog, dockerLog, output, option] = process.argv
assert(option === undefined || option === '--save-image', 'Unknown release option')
assert(output, 'Expected the package log, Docker suite log and a new output path')
const read = path => readFileSync(path, 'utf8')
const sha256 = path => createHash('sha256').update(readFileSync(path)).digest('hex')
const run = (command, ...args) => execFileSync(command, args, {
  timeout: 60_000, encoding: 'utf8', windowsHide: true
}).trim()

const revision = run('git', 'rev-parse', 'HEAD')
if (process.env.GIT_COMMIT) assert.equal(revision, process.env.GIT_COMMIT)
const inputs = ['pom.xml', 'src/main', 'docker', 'LICENSE', 'NOTICE']
assert.equal(run('git', 'status', '--porcelain', '--', ...inputs), '', 'Dirty release inputs')

const build = read(buildLog)
const suite = read(dockerLog)
for (const log of [build, suite]) {
  assert.match(log, /^\[INFO\] BUILD SUCCESS\s*$/m)
  assert.doesNotMatch(log, /^\[ERROR\]/m)
}
const maven = Array.from(build.matchAll(/^\[INFO\] Including (\S+) in the shaded jar\.\r?$/gm), m => m[1]).sort()
assert(maven.some(coordinate => coordinate.startsWith('io.github.mraysmit:raftlog-core:jar:')))
assert(maven.some(coordinate => coordinate.startsWith('io.grpc:grpc-netty:jar:')))
assert.equal(new Set(maven).size, maven.length, 'More than one package run in this log')
const lock = 'src/main/ui/package-lock.json'
const npm = Object.entries(JSON.parse(read(lock)).packages)
  .filter(([path, meta]) => path && !meta.dev)
  .map(([path, meta]) => {
    assert(meta.version && meta.integrity, path)
    return { path, version: meta.version, integrity: meta.integrity }
  })
assert(npm.some(({path}) => path === 'node_modules/react'))

const jar = sha256('target/qraft.jar')
assert(suite.includes(jar + '  /app/qraft.jar'), 'The tested JAR differs from the candidate')
const image = JSON.parse(run('docker', 'image', 'inspect', 'qraft-runtime:test'))[0]
assert.match(image.Id, /^sha256:[a-f0-9]{64}$/)
assert(suite.includes('Runtime image ID ' + image.Id), 'The image tag moved after inspection')
assert.equal(image.Config.User, 'qraft')
assert.deepEqual(image.Config.Entrypoint, ['/docker-entrypoint.sh'])
const inspect = (...cmd) => run('docker', 'run', '--rm', '--pull=never', '--network', 'none',
  '--entrypoint', '/bin/sh', image.Id, '-ec', ...cmd)
const files = {
  '/app/qraft.jar': jar,
  '/docker-entrypoint.sh': sha256('docker/docker-entrypoint.sh'),
  '/usr/share/doc/qraft/LICENSE': sha256('LICENSE'),
  '/usr/share/doc/qraft/NOTICE': sha256('NOTICE')
}
const hashes = inspect('sha256sum ' + Object.keys(files).join(' ')).split(/\r?\n/)
assert.deepEqual(hashes, Object.entries(files).map(([file, digest]) => digest + '  ' + file))
const alpine = [...new Set(inspect(`awk -F: '/^V:/{v=$2} /^o:/{print $2 "=" v}' /lib/apk/db/installed`)
  .split(/\r?\n/))].sort()
assert(alpine.some(origin => origin.startsWith('busybox=')))
const tested = [...new Set(Array.from(suite.matchAll(/^alpine-origin=(\S+)\r?$/gm), m => m[1]))].sort()
assert.deepEqual(alpine, tested, 'The package inventory changed after the Docker suite')
const manifest = {
  revision, build: process.env.BUILD_NUMBER || null,
  inputs: Object.fromEntries(['pom.xml', lock, 'docker/Dockerfile'].map(path => [path, sha256(path)])),
  buildLogSha256: sha256(buildLog), dockerLogSha256: sha256(dockerLog),
  imageId: image.Id, os: image.Os, architecture: image.Architecture, layers: image.RootFS.Layers,
  java: inspect('java -version 2>&1'), alpineVersion: inspect('cat /etc/alpine-release'),
  files, maven, npm, alpine
}
if (option === '--save-image') {
  // Save by immutable ID. Importing this archive must not move another build's local test tag.
  const archive = 'target/qraft-runtime.tar'
  execFileSync('docker', ['image', 'save', '--output', archive, image.Id],
    { timeout: 240_000, windowsHide: true })
  const hash = createHash('sha256')
  for await (const chunk of createReadStream(archive)) hash.update(chunk)
  manifest.imageArchiveSha256 = hash.digest('hex')
}
writeFileSync(output, JSON.stringify(manifest, null, 2) + '\n', { flag: 'wx' })
console.log({ revision, jar, imageId: image.Id, manifestSha256: sha256(output),
  maven: maven.length, npmRuntimeLockEntries: npm.length, alpineSources: alpine.length })
