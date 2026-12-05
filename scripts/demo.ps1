param(
    [Parameter(Mandatory = $true, Position = 0)]
    [ValidateSet("status", "setpoint", "simulate-stall")]
    [string] $Action,
    [int] $PositionMm = 800,
    [int] $VelocityMmPerSecond = 40
)

$ErrorActionPreference = "Stop"
$baseUrl = if ($env:OPENTRON_BASE_URL) { $env:OPENTRON_BASE_URL.TrimEnd("/") } else { "http://127.0.0.1:8000" }

switch ($Action) {
    "status" {
        Invoke-RestMethod -Method Get -Uri "$baseUrl/api/qnx/status"
    }
    "setpoint" {
        $body = @{
            targetPositionMm = $PositionMm
            maxVelocityMmPerSecond = $VelocityMmPerSecond
        } | ConvertTo-Json
        Invoke-RestMethod -Method Post -Uri "$baseUrl/api/qnx/setpoint" `
            -ContentType "application/json" -Body $body
    }
    "simulate-stall" {
        Invoke-RestMethod -Method Post -Uri "$baseUrl/api/qnx/simulate-stall"
    }
}
