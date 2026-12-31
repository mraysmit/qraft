# Qraft Docker starter: the clusters to start by hand
param(
    [string]$Service = "help"
)

function Write-QraftServerUrl {
    param([string]$ComposeFile, [string]$Server)
    $mapping = docker compose -f $ComposeFile port $Server 8080
    if ($LASTEXITCODE -ne 0 -or "$mapping" -notmatch ':(\d+)$') {
        throw "No published HTTP port for $Server"
    }
    Write-Host "  ${Server}: http://localhost:$($Matches[1])" -ForegroundColor White
}

switch ($Service) {
    "cluster" {
        & (Join-Path $PSScriptRoot "build-runtime.ps1")
        Write-Host "Starting Qraft single-server development environment..." -ForegroundColor Green
        $file = "$PSScriptRoot/compose/docker-compose-single-server.yml"
        docker compose -f $file up -d --build
        if ($LASTEXITCODE -ne 0) { throw "Failed to start server" }
        Write-QraftServerUrl $file "server"
    }
    "multinode" {
        & (Join-Path $PSScriptRoot "build-runtime.ps1")
        Write-Host "Starting Qraft multi-node cluster..." -ForegroundColor Green
        $file = "$PSScriptRoot/compose/docker-compose-cluster.yml"
        docker compose -f $file up -d --build
        if ($LASTEXITCODE -ne 0) { throw "Failed to start cluster" }
        foreach ($number in 1..3) { Write-QraftServerUrl $file "server$number" }
    }
    "stop" {
        Write-Host "Stopping services..." -ForegroundColor Yellow
        docker compose -f "$PSScriptRoot/compose/docker-compose-single-server.yml" down
        if ($LASTEXITCODE -ne 0) { throw "Failed to stop the Compose project" }
        docker compose -f "$PSScriptRoot/compose/docker-compose-cluster.yml" down
        if ($LASTEXITCODE -ne 0) { throw "Failed to stop the Compose project" }
        docker compose -f "$PSScriptRoot/compose/docker-compose-5node.yml" down
        if ($LASTEXITCODE -ne 0) { throw "Failed to stop the Compose project" }
        docker compose -f "$PSScriptRoot/compose/docker-compose-network-test.yml" down
        if ($LASTEXITCODE -ne 0) { throw "Failed to stop the Compose project" }
        Write-Host "Services stopped." -ForegroundColor Green
    }
    "status" {
        Write-Host "Qraft Services:" -ForegroundColor Green
        docker ps --filter "name=qraft-" --format "table {{.Names}}\t{{.Status}}\t{{.Ports}}"
    }
    default {
        Write-Host "Qraft Docker Starter" -ForegroundColor Green
        Write-Host "Usage: .\start.ps1 <service>" -ForegroundColor Yellow
        Write-Host ""
        Write-Host "Clusters:" -ForegroundColor Cyan
        Write-Host "  cluster      - Start one server with a client, for development"
        Write-Host "  multinode    - Start three servers"
        Write-Host ""
        Write-Host "Management:" -ForegroundColor Cyan
        Write-Host "  stop         - Stop all services"
        Write-Host "  status       - Show service status"
        Write-Host ""
        Write-Host "Five servers and the network-partition cluster: .\start-quick.ps1 cluster 5node"
        Write-Host "The observability stack: .\start-observability.ps1"
        Write-Host ""
        Write-Host "Examples:" -ForegroundColor Green
        Write-Host "  .\start.ps1 cluster      # Development"
        Write-Host "  .\start.ps1 multinode    # Three servers"
    }
}
