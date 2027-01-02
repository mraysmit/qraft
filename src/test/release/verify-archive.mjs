// Verify a downloaded Qraft archive against its Jenkins console and the requested Git revision.
// This is a consistency check. It assumes a trusted Jenkins instance and local Git object store.
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { createReadStream, readFileSync, readdirSync } from 'node:fs'
import { basename, join } from 'node:path'

const [, , directory, revision] = process.argv
assert(directory && revision, 'Expected a Qraft-<build> directory and full Git revision')
assert.match(revision, /^[a-f0-9]{40}$/)
const build = /^Qraft-([1-9]\d*)$/.exec(basename(directory))?.[1]
assert(build, 'Use the retained Qraft-<build> directory')
const hash = data => createHash('sha256').update(data).digest('hex')
const read = file => readFileSync(join(directory, file))
const source = file => hash(execFileSync('git', ['cat-file', 'blob', revision + ':' + file], { windowsHide: true }))
const log = read('console.log').toString('utf8')
assert.match(log, /(?:^|\n)Finished: SUCCESS\s*$/, 'build result')
assert(log.includes('Checking out Revision ' + revision), 'checkout revision')
const bytes = read('archive/logs/candidate.json')
const digest = hash(bytes)
const printed = Array.from(log.matchAll(/manifestSha256:\s*'([a-f0-9]{64})'/g), match => match[1])
assert.deepEqual(printed, [digest], 'manifest digest')
const manifest = JSON.parse(bytes)
assert.equal(manifest.build, build, 'build number')
assert.equal(manifest.revision, revision, 'manifest revision')
const jar = hash(read('archive/target/qraft.jar'))
assert.equal(jar, manifest.files['/app/qraft.jar'], 'JAR digest')

// Earlier manifests covered the JAR and the local image ID only. Report the absence of
// an archive explicitly so callers that need to load the image can reject those builds.
let imageArchiveSha256 = null
if (Object.hasOwn(manifest, 'imageArchiveSha256')) {
  const stream = createReadStream(join(directory, 'archive/target/qraft-runtime.tar'))
  const digest = createHash('sha256')
  for await (const chunk of stream) digest.update(chunk)
  imageArchiveSha256 = digest.digest('hex')
  assert.equal(imageArchiveSha256, manifest.imageArchiveSha256, 'image archive digest')
}

function checkLog(stage, expected) {
  const names = readdirSync(join(directory, 'archive/logs')).filter(name =>
    name.startsWith('qraft-' + stage + '-') && name.endsWith('-' + build + '.log'))
  assert.equal(names.length, 1, 'expected exactly one ' + stage + ' log')
  const data = read('archive/logs/' + names[0])
  assert.equal(hash(data), expected, (stage === 'docker' ? 'Docker' : 'package') + ' log digest')
  const content = data.toString('utf8')
  assert.match(content, /^\[INFO\] BUILD SUCCESS\s*$/m)
  assert.doesNotMatch(content, /^\[ERROR\]/m)
  return content
}
checkLog('default', manifest.buildLogSha256)
const suite = checkLog('docker', manifest.dockerLogSha256)
assert.match(manifest.imageId, /^sha256:[a-f0-9]{64}$/)
assert(suite.includes('Runtime image ID ' + manifest.imageId), 'runtime image')
assert(suite.includes(jar + '  /app/qraft.jar'), 'tested JAR')
for (const file of ['pom.xml', 'src/main/ui/package-lock.json', 'docker/Dockerfile']) {
  assert.equal(manifest.inputs[file], source(file), file)
}
assert.deepEqual(manifest.files, {
  '/app/qraft.jar': jar, '/docker-entrypoint.sh': source('docker/docker-entrypoint.sh'),
  '/usr/share/doc/qraft/LICENSE': source('LICENSE'), '/usr/share/doc/qraft/NOTICE': source('NOTICE')
})
console.log(JSON.stringify({ build, revision, jar, imageId: manifest.imageId, imageArchiveSha256, manifestSha256: digest }))
