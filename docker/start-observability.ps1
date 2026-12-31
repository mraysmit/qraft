# Qraft Observability Stack Startup Script
# Starts Grafana + Tempo + Prometheus + Loki + OTel Collector

param(
    [switch]$Down,
    [switch]$Clean,
    [switch]$Logs,
    [switch]$Status
)

$ComposeFile = "$PSScriptRoot\compose\docker-compose-observability.yml"

if ($Down) {
    Write-Host "Stopping observability stack. Its data volumes are kept..." -ForegroundColor Yellow
    docker compose -f $ComposeFile down
    exit $LASTEXITCODE
}

if ($Clean) {
    Write-Host "Removing the observability stack and its data volumes..." -ForegroundColor Yellow
    # Only what this compose file defines. Other projects' volumes are left alone.
    docker compose -f $ComposeFile down -v
    exit $LASTEXITCODE
}

if ($Logs) {
    docker compose -f $ComposeFile logs -f
    exit $LASTEXITCODE
}

if ($Status) {
    docker compose -f $ComposeFile ps
    exit $LASTEXITCODE
}

Write-Host ""
Write-Host "========================================" -ForegroundColor Cyan
Write-Host "  Qraft Observability Stack Startup" -ForegroundColor Cyan
Write-Host "========================================" -ForegroundColor Cyan
Write-Host ""

# Check Docker is running
$dockerStatus = docker info 2>&1
if ($LASTEXITCODE -ne 0) {
    Write-Host "[ERROR] Docker is not running. Please start Docker Desktop." -ForegroundColor Red
    exit 1
}

Write-Host "[1/3] Starting observability stack..." -ForegroundColor Green
docker compose -f $ComposeFile up -d --build
if ($LASTEXITCODE -ne 0) { throw "Failed to start the observability stack" }

Write-Host ""
Write-Host "[2/3] Waiting for services to be healthy..." -ForegroundColor Green

$maxWait = 60
$waited = 0
$healthy = $false

while ($waited -lt $maxWait) {
    $grafanaHealth = docker inspect --format='{{.State.Health.Status}}' qraft-grafana 2>$null
    if ($grafanaHealth -eq "healthy") {
        $healthy = $true
        break
    }
    Start-Sleep -Seconds 2
    $waited += 2
    Write-Host "  Waiting... ($waited/$maxWait seconds)" -ForegroundColor Gray
}

if (-not $healthy) {
    throw "Grafana did not become healthy in 60 seconds"
}

function Get-ObservabilityPort([string]$Service, [int]$Port) {
    $mapping = docker compose -f $ComposeFile port $Service $Port
    if ($LASTEXITCODE -ne 0 -or "$mapping" -notmatch ':([1-9]\d*)$') {
        throw "No host port for $Service/$Port"
    }
    return $Matches[1]
}

$grafanaPort = Get-ObservabilityPort grafana 3000
$prometheusPort = Get-ObservabilityPort prometheus 9090
$tempoPort = Get-ObservabilityPort tempo 3200
$lokiPort = Get-ObservabilityPort loki 3100
$grpcPort = Get-ObservabilityPort otel-collector 4317
$httpPort = Get-ObservabilityPort otel-collector 4318

Write-Host ""
Write-Host "[3/3] Stack is ready!" -ForegroundColor Green
Write-Host ""
Write-Host "========================================" -ForegroundColor Cyan
Write-Host "  Access Points:" -ForegroundColor Cyan
Write-Host "========================================" -ForegroundColor Cyan
Write-Host ""
Write-Host "  Grafana:         http://localhost:$grafanaPort" -ForegroundColor White
Write-Host "                   Login: admin / admin" -ForegroundColor Gray
Write-Host ""
Write-Host "  Prometheus:      http://localhost:$prometheusPort" -ForegroundColor White
Write-Host "  Tempo (API):     http://localhost:$tempoPort" -ForegroundColor White
Write-Host "  Loki (API):      http://localhost:$lokiPort" -ForegroundColor White
Write-Host ""
Write-Host "  OTel Collector:" -ForegroundColor White
Write-Host "    OTLP gRPC:     localhost:$grpcPort" -ForegroundColor Gray
Write-Host "    OTLP HTTP:     localhost:$httpPort" -ForegroundColor Gray
Write-Host ""
Write-Host "========================================" -ForegroundColor Cyan
Write-Host "  Configure Qraft to send telemetry:" -ForegroundColor Cyan
Write-Host "========================================" -ForegroundColor Cyan
Write-Host ""
Write-Host "  Set these in each server's configuration file:" -ForegroundColor White
Write-Host "    server.telemetry.enabled        true" -ForegroundColor Gray
Write-Host "    server.telemetry.otlpEndpoint   http://localhost:$grpcPort" -ForegroundColor Gray
Write-Host ""
Write-Host "  Prometheus scrapes server.telemetry.prometheusPort on this machine:" -ForegroundColor White
Write-Host "    9464 for one server, 9471 to 9473 for three" -ForegroundColor Gray
Write-Host ""
Write-Host "========================================" -ForegroundColor Cyan
Write-Host "  Commands:" -ForegroundColor Cyan
Write-Host "========================================" -ForegroundColor Cyan
Write-Host ""
Write-Host "  Stop stack:      .\start-observability.ps1 -Down     (keeps the data)" -ForegroundColor Gray
Write-Host "  Remove data:     .\start-observability.ps1 -Clean" -ForegroundColor Gray
Write-Host "  View logs:       .\start-observability.ps1 -Logs" -ForegroundColor Gray
Write-Host "  Check status:    .\start-observability.ps1 -Status" -ForegroundColor Gray
Write-Host ""
