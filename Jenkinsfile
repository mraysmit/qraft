pipeline {
    agent { label 'linux' }

    options {
        disableConcurrentBuilds()
        skipDefaultCheckout(true)
        timestamps()
        timeout(time: 60, unit: 'MINUTES')
        buildDiscarder(logRotator(numToKeepStr: '20', artifactNumToKeepStr: '10'))
    }

    parameters {
        choice(name: 'MUTATION_TESTING', choices: ['off', 'dry-run', 'run'],
               description: 'off runs the three suites. dry-run and run start PIT mutation testing of one batch instead of them: dry-run collects coverage and generates the mutants of the batch without running tests against them; run analyses the batch.')
        choice(name: 'MUTATION_BATCH', choices: ['01', '02', '03', '04', '05'],
               description: 'The batch of at most ten mutants that PIT works on: the POM profile pit-batch-<number> (docs/TESTING.md).')
    }

    environment {
        // The directory names the exact build: a new version installs beside the old one instead of being skipped.
        JAVA_HOME = "${WORKSPACE}@tools/sapmachine-jdk-27.0.1.1"
        PATH = "${WORKSPACE}@tools/sapmachine-jdk-27.0.1.1/bin:${env.PATH}"
    }

    stages {
        stage('Checkout') {
            steps {
                deleteDir()
                checkout scm
                sh 'git rev-parse HEAD'
            }
        }

        stage('Toolchain and Docker') {
            steps {
                sh '''#!/usr/bin/env bash
set -euo pipefail
if [[ ! -x "$JAVA_HOME/bin/javac" ]]; then
    mkdir -p "$JAVA_HOME"
    archive="${JAVA_HOME}.tar.gz"
    curl --fail --location --retry 3 --connect-timeout 20 --max-time 600 \
        --output "$archive" \
        https://github.com/SAP/SapMachine/releases/download/sapmachine-27.0.1.1/sapmachine-jdk-27.0.1.1_linux-x64_bin.tar.gz
    printf '%s  %s\\n' 3245b5678e7a1dafd38637a12f795518f13e2781fd1a6d23629f0200fd397139 "$archive" | sha256sum --check -
    tar -xzf "$archive" -C "$JAVA_HOME" --strip-components=1
    rm -- "$archive"
fi
if ! grep -qx 'JAVA_VERSION="27.0.1.1"' "$JAVA_HOME/release"; then
    echo "The JDK in $JAVA_HOME is not 27.0.1.1:" >&2
    grep '^JAVA_VERSION=' "$JAVA_HOME/release" >&2 || true
    exit 1
fi
java --version
javac --version
mvn --version
docker version
docker compose version
'''
            }
        }

        // PIT is on ice since 2026-10-11, at the owner's decision (docs/TESTING.md): leave MUTATION_TESTING
        // at off. The stage stays so that nothing has to be rebuilt if it is taken up again.
        stage('PIT mutation testing') {
            // Instead of the suites, not beside them. PIT changes the compiled classes in memory, in its
            // own JVMs: no source file and no class file in this workspace is changed. The POM's profile
            // mutation-testing configures it, and the profile of the chosen batch selects at most ten
            // mutants.
            when { expression { (params.MUTATION_TESTING ?: 'off') != 'off' } }
            // A batch is at most ten mutants. One that makes a test hang costs most of a minute, and the others far less,
            // so a batch that runs longer than this has gone wrong and is stopped.
            options { timeout(time: 20, unit: 'MINUTES') }
            steps {
                sh '''#!/usr/bin/env bash
set -uo pipefail
batch="${MUTATION_BATCH:-01}"
if [[ ! "$batch" =~ ^[0-9][0-9]$ ]]; then
    echo "MUTATION_BATCH must be a two-digit batch number: $batch" >&2
    exit 2
fi
dry_run=()
if [[ "${MUTATION_TESTING:-off}" == dry-run ]]; then
    dry_run=(-Dpit.dryRun=true)
fi
mkdir -p logs
mvn -B -Dstyle.color=never -Dmaven.repo.local="$WORKSPACE@repository" "-Pmutation-testing,pit-batch-$batch" "${dry_run[@]}" \
    clean test-compile org.pitest:pitest-maven:mutationCoverage 2>&1 \
    | tee "logs/qraft-pit-batch-$batch-$(date -u +%Y-%m-%d_%H-%M-%S)-$BUILD_NUMBER.log"
exit "${PIPESTATUS[0]}"
'''
            }
            post {
                always {
                    sh '''#!/usr/bin/env bash
set -euo pipefail
if [[ -d target/pit-reports ]]; then
    mkdir -p reports/pit
    cp -a target/pit-reports/. reports/pit/
fi
'''
                }
            }
        }

        stage('Default tests and coverage gates') {
            when { expression { (params.MUTATION_TESTING ?: 'off') == 'off' } }
            steps {
                sh '''#!/usr/bin/env bash
set -uo pipefail
mkdir -p logs
mvn -B --fail-at-end -Dstyle.color=never -Dmaven.repo.local="$WORKSPACE@repository" clean install 2>&1 \
    | tee "logs/qraft-default-$(date -u +%Y-%m-%d_%H-%M-%S)-$BUILD_NUMBER.log"
exit "${PIPESTATUS[0]}"
'''
            }
            post {
                always {
                    sh '''#!/usr/bin/env bash
set -euo pipefail
if [[ -d target/surefire-reports ]]; then
    mkdir -p reports/default
    cp -a target/surefire-reports/. reports/default/
fi
if [[ -d target/site/jacoco ]]; then
    mkdir -p coverage
    cp -a target/site/jacoco/. coverage/
fi
if [[ -f target/site/ui-coverage/coverage-summary.json ]]; then
    mkdir -p coverage/ui
    cp target/site/ui-coverage/coverage-{summary,final}.json coverage/ui/
fi
'''
                }
            }
        }

        stage('End-to-end tests') {
            when { expression { (params.MUTATION_TESTING ?: 'off') == 'off' } }
            steps {
                catchError(buildResult: 'FAILURE', stageResult: 'FAILURE') {
                    sh '''#!/usr/bin/env bash
set -uo pipefail
rm -rf -- target/surefire-reports
mvn -B -Dstyle.color=never -Dmaven.repo.local="$WORKSPACE@repository" test \
    -Dgroups=e2e -Dtest.excludedGroups= -DskipVitest=true 2>&1 \
    | tee "logs/qraft-e2e-$(date -u +%Y-%m-%d_%H-%M-%S)-$BUILD_NUMBER.log"
exit "${PIPESTATUS[0]}"
'''
                }
            }
            post {
                always {
                    sh '''#!/usr/bin/env bash
set -euo pipefail
if [[ -d target/surefire-reports ]]; then
    mkdir -p reports/e2e
    cp -a target/surefire-reports/. reports/e2e/
fi
'''
                }
            }
        }

        stage('Docker cluster tests') {
            when { expression { (params.MUTATION_TESTING ?: 'off') == 'off' } }
            steps {
                catchError(buildResult: 'FAILURE', stageResult: 'FAILURE') {
                    sh '''#!/usr/bin/env bash
set -uo pipefail
rm -rf -- target/surefire-reports
mvn -B -Dstyle.color=never -Dmaven.repo.local="$WORKSPACE@repository" test \
    '-Dgroups=docker|slow' -Dtest.excludedGroups= -DskipVitest=true 2>&1 \
    | tee "logs/qraft-docker-$(date -u +%Y-%m-%d_%H-%M-%S)-$BUILD_NUMBER.log"
exit "${PIPESTATUS[0]}"
'''
                }
            }
            post {
                always {
                    sh '''#!/usr/bin/env bash
set -euo pipefail
if [[ -d target/surefire-reports ]]; then
    mkdir -p reports/docker
    cp -a target/surefire-reports/. reports/docker/
fi
'''
                }
            }
        }

        stage('Release inventory') {
            when { expression { (params.MUTATION_TESTING ?: 'off') == 'off' && currentBuild.currentResult == 'SUCCESS' } }
            steps {
                sh '''#!/usr/bin/env bash
set -euo pipefail
package_log=(logs/qraft-default-*-"$BUILD_NUMBER".log)
docker_log=(logs/qraft-docker-*-"$BUILD_NUMBER".log)
[[ ${#package_log[@]} == 1 && ${#docker_log[@]} == 1 ]]
target/node/node/node --test src/test/release/verify-archive.test.mjs
target/node/node/node src/test/release/verify-candidate.mjs "${package_log[0]}" "${docker_log[0]}" logs/candidate.json --save-image
'''
                archiveArtifacts artifacts: 'target/qraft.jar,target/qraft-runtime.tar', fingerprint: true
            }
        }
    }

    post {
        always {
            junit testResults: 'reports/**/TEST-*.xml', allowEmptyResults: true
            archiveArtifacts artifacts: 'logs/**, reports/**, coverage/**, **/hs_err_pid*.log, **/replay_pid*.log',
                             allowEmptyArchive: true
        }
    }
}
