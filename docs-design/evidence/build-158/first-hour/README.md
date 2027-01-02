# Build 158 first-hour evidence

The [first-hour report](../../../endurance-build-158-first-hour.md) covers the two-worker
run on 2 January 2027. The cutoff was 19:31:12 UTC+8. Only the 351 completed windows
are included. This is an interim checkpoint for the [longer exercise](../../../production-readiness-2027-01-02.md#long-run-status-at-launch).

## Files in Git

| File | Contents |
|---|---|
| [manifest.json](manifest.json) | Git revision, Jenkins build, package and image digests, two duplicate-write checks, workload totals and archive identity |
| [checkpoint.json](checkpoint.json) | Independent voter observations just after the cutoff and the sizes and SHA-256 digests of the 20 source files |
| [windows.csv](windows.csv) | 351 windows with local completion times, workers, cycles, request counts and active rates |
| [latencies.csv](latencies.csv) | 2,808 measurements, one row per window, worker and operation with sample count and p50, p95 and p99 in microseconds |
| [resources.csv](resources.csv) | 1,056 samples of Raft state, storage, threads, open descriptors and JVM counters |
| [metrics.json](metrics.json) | Throughput and latency summaries, four time periods, slowest write p99 window and per-voter ranges |
| [trends.json](trends.json) | Post-compaction medians, old-generation drops and garbage collection counts per voter |
| [audit.json](audit.json) | Event counts by voter and format, diagnostics and four correlated snapshot refusals |

Join the tables on `window`. Window zero in the resource table is the baseline. The CSV
times use UTC+8. The request counts include repeated indexed reads and exclude maintenance
heartbeats. Sum `requests` in the window table or `count` in the latency table to recover
1,791,130 calls. The latency percentiles describe individual workers within one window.
Averaging them cannot give the p99 for the entire hour.

The `rate`, `p99us` and per-voter `stats` arrays in `metrics.json` give minimum,
lower median and maximum. The JVM columns beginning at `S0C` in `resources.csv`
keep the original `jstat -gc` headings. Heap sizes are in KiB and collection times in
seconds. The compaction comparison in `trends.json` uses samples with a 31-byte WAL
and matching snapshot and applied indexes. The four groups for each voter therefore
cover different windows.

## Original capture on the exercise host

Under the [project logging rules](../../../../docs/PROJECT_STANDARDS.md#62-log-locations),
generated logs stay outside Git. The project-local archive
`logs/evidence/build-158/first-hour.tar.gz` contains the original capture, observer
records, candidate identifiers, analysis scripts and reference results. The original
files also remain under `logs/duration-f4194bf/`. Preserve the archive separately if
moving the checkout. A clone contains the measurements and fingerprints only.

From the repository root, verify the local archive before extracting it into a new
directory. The paths in the checkpoint inventory are relative to the extracted
`checkpoint/` directory.

```powershell
$ErrorActionPreference = 'Stop'
$evidence = 'docs-design/evidence/build-158/first-hour'
$archive = (Get-Content "$evidence/manifest.json" -Raw | ConvertFrom-Json).localArchive
if ((Get-FileHash -LiteralPath $archive.path -Algorithm SHA256).Hash -ne $archive.sha256) {
    throw 'Archive digest mismatch'
}
$copy = (New-Item -ItemType Directory -Path "logs/evidence/replay-$([guid]::NewGuid())").FullName
tar -xzf $archive.path -C $copy
if ($LASTEXITCODE -ne 0) { throw 'Archive extraction failed' }
$index = Get-Content "$evidence/checkpoint.json" -Raw | ConvertFrom-Json
foreach ($file in $index.inventory) {
    $path = Join-Path "$copy/checkpoint" $file.file
    if ((Get-Item -LiteralPath $path).Length -ne $file.bytes -or
        (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash -ne $file.sha256) {
        throw "Source mismatch in $($file.file)"
    }
}
```

To reproduce the analysis, run these commands from the extracted `checkpoint/`
directory with Node.js 24. The workload uses local time. The server logs use UTC.
The commands read the saved files without contacting any voter.

```powershell
node --test compare.test.mjs
if ($LASTEXITCODE -ne 0) { throw 'Comparison tests failed' }
node metrics.mjs hour1 replay-metrics.json '19:31:12.000'
if ($LASTEXITCODE -ne 0) { throw 'Workload analysis failed' }
node trends.mjs hour1/maven.log replay-metrics.json replay-trends.json
if ($LASTEXITCODE -ne 0) { throw 'Resource analysis failed' }
node verify.mjs hour1 replay-audit.json '2027-01-02 11:31:12.000'
if ($LASTEXITCODE -ne 0) { throw 'Log comparison failed' }
foreach ($name in 'metrics', 'trends', 'audit') {
    if ((Get-FileHash "replay-$name.json").Hash -ne (Get-FileHash "hour1-$name.json").Hash) {
        throw "Different result for $name"
    }
}
```

The archive was restored and all 33 files matched the original bytes. The replay
passed all ten comparison checks and reproduced all three reference results exactly.
