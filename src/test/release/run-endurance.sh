#!/usr/bin/env bash
# Run from the dedicated Jenkins workspace. The workload and the JAR belong to the same build.
set -euo pipefail
case "$1" in
    smoke) duration=90 ;;
    72h) duration=259200 ;;
    7d) duration=604800 ;;
    *) exit 64 ;;
esac
[[ $BUILD_NUMBER =~ ^[0-9]+$ && $JOB_NAME == Qraft-Endurance ]]
root=$PWD
archive=$root/evidence
cd pinned
if [[ $1 == 7d ]]; then
    (cd "$archive" && sha256sum -c 72h.sha256)
fi
d=$archive/$1
project=qraft-endurance-$BUILD_NUMBER-$1
mkdir "$d"
source_dir=${JENKINS_HOME:-/var/lib/jenkins}/jobs/Qraft/builds/158/archive
jar=25b83e36faea98fea2456175510f8660d70529c541aa2bada039f144709c328b
export QRAFT_SOAK_IMAGE=sha256:cf51aa941c31b41bc0c44885df188232f8f9f6495eae28952efc19f69ae6e9ad
cp "$source_dir/logs/candidate.json" "$d/"
cp "$source_dir/target/qraft.jar" target/qraft.jar
echo "dba4a2fe5d4f84834e55a9173823c0e3c8f39459fff967859947becb047b1946  $d/candidate.json" | sha256sum -c -
echo "$jar  target/qraft.jar" | sha256sum -c -
[[ $(docker image inspect --format '{{.Id}}' "$QRAFT_SOAK_IMAGE") == "$QRAFT_SOAK_IMAGE" ]]
[[ $(df -Pk . | awk 'END{print $4}') -gt 47185920 ]]
printf '{"project":"%s","sha256":"%s","seconds":%s,"workers":2,"started":"%s"}\n' \
    "$project" "$jar" "$duration" "$(date -u -Is)" > "$d/stage.json"
cp "$archive"/{pipeline-revision.txt,compile.log,checks.log} "$d/"
cat > "$d/limits.yml" <<'EOF'
x-limits: &limits
  cpus: 1.0
  mem_limit: 960m
  pids_limit: 512
  logging:
    driver: local
    options:
      max-size: "20m"
      max-file: "4"
services:
  server1: *limits
  server2: *limits
  server3: *limits
EOF
compose=(docker compose -p "$project" -f src/test/resources/readiness/soak.yml -f "$d/limits.yml")
"${compose[@]}" config > "$d/config.yml"
[[ -z $(docker ps -aq --filter "label=com.docker.compose.project=$project") ]]

# Copy closed rolls before Logback's retention limit can evict them. At shutdown
# verify that the final copy did not replace an already collected roll.
capture() {
    local node id file stamp name out
    for node in server{1..3}; do
        id=${ids[$node]}
        out=$d/files-$node/archive
        mkdir -p "$out"
        docker exec "$id" sh -ec 'for f in /app/logs/archive/*.gz; do
            if test -f "$f"; then stat -c "%Y %n" "$f"; fi
        done' > "$d/$node.rolls"
        while read -r stamp file; do
            name=${file##*/}
            [[ $name =~ ^qraft-server\.[0-9-]+\.[0-9]+\.(json|log)\.gz$ ]]
            if [[ ! -e $out/$name ]] && (( $(date +%s) - stamp > 60 )); then
                docker cp "$id:$file" "$out/$name"
                gzip -t "$out/$name"
                (cd "$d" && sha256sum "files-$node/archive/$name") >> "$d/rolls.sha256"
            fi
        done < "$d/$node.rolls"
    done
}

declare -A ids=()
readers=()
finish() {
    local status=$? id node pid
    trap - EXIT
    set +e
    if [[ -n ${workload:-} ]]; then kill "$workload"; wait "$workload"; fi
    "${compose[@]}" stop --timeout 45 2>&1 | tee "$d/stop.log" || status=1
    for pid in "${readers[@]}"; do wait "$pid" || status=1; done
    for node in "${!ids[@]}"; do
        id=${ids[$node]}
        docker cp "$id:/app/logs/." "$d/files-$node" || status=1
        docker inspect --format '{{.State.ExitCode}} {{.State.OOMKilled}} {{.RestartCount}}' "$id" \
            | tee "$d/$node.exit" || status=1
        grep -qx '143 false 0' "$d/$node.exit" || status=1
    done
    if [[ -f $d/rolls.sha256 ]]; then (cd "$d" && sha256sum -c rolls.sha256) || status=1; fi
    cp -r target/surefire-reports "$d/" || status=1
    if [[ -d logs ]]; then cp -r logs "$d/" || status=1; fi
    date -u -Is > "$d/stopped.txt"
    "$NODE" "$root/src/test/release/audit-endurance.mjs" "$d" | tee "$archive/$1.json" || status=1
    if (( status == 0 )); then
        "${compose[@]}" down 2>&1 | tee "$archive/$1.cleanup.log" || status=1
        if grep -Ei 'error|fatal|exception|^\s+at ' "$archive/$1.cleanup.log"; then status=1; fi
    fi
    cd "$archive" || exit 1
    tar -czf "$1.tar.gz" "$1" || exit 1
    gzip -t "$1.tar.gz" || exit 1
    if (( status == 0 )); then
        sha256sum "$1.tar.gz" "$1.json" "$1.cleanup.log" > "$1.sha256" || exit 1
    fi
    exit "$status"
}
trap 'finish "$1"' EXIT
trap 'exit 1' TERM INT
"${compose[@]}" up -d --wait --wait-timeout 120 2>&1 | tee "$d/start.log"
for node in server{1..3}; do
    id=$("${compose[@]}" ps -q "$node")
    [[ $id =~ ^[a-f0-9]{64}$ ]]
    [[ $(docker inspect --format '{{.Image}} {{.RestartCount}}' "$id") == "$QRAFT_SOAK_IMAGE 0" ]]
    ids[$node]=$id
    echo "$id" >> "$d/ids.log"
    docker logs --follow "$id" > "$d/$node.log" 2> "$d/$node.err" &
    readers+=("$!")
done

start=$SECONDS
mvn -B -Dstyle.color=never -Dmaven.repo.local="$WORKSPACE@repository" jacoco:prepare-agent surefire:test \
    -Dtest=DockerEnduranceTest -Dtest.excludedGroups= -DskipVitest=true "-Dtest.log.directory=$d" \
    "-Dqraft.soak.containers=$(paste -sd, "$d/ids.log")" "-Dqraft.soak.seconds=$duration" \
    -Dqraft.soak.workers=2 > "$d/maven.log" 2>&1 &
workload=$!
next=$SECONDS
while kill -0 "$workload" 2>/dev/null; do
    if (( SECONDS >= next )); then
        capture
        for pid in "${readers[@]}"; do kill -0 "$pid"; done
        [[ $(df -Pk . | awk 'END{print $4}') -gt 33554432 ]]
        echo "$(date -u -Is) elapsed=$((SECONDS-start)) target=$duration"
        tail -n 2 "$d/maven.log"
        next=$((SECONDS+600))
    fi
    sleep 5
done
result=0
wait "$workload" || result=$?
workload=
tail -n 20 "$d/maven.log"
printf '%d\n' "$((SECONDS-start))" > "$d/elapsed.txt"
(( result == 0 && SECONDS-start >= duration ))
