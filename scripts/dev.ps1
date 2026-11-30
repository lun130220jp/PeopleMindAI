param(
    [string]$Local = '',
    [switch]$Docker,
    [switch]$Status,
    [switch]$Build
)
$ErrorActionPreference = 'Stop'
$devArgs = @((Join-Path $PSScriptRoot 'dev.mjs'))
if ($Status) { $devArgs += 'status' }
elseif ($Docker) { $devArgs += 'docker' }
else { $devArgs += @('local', '--local', $Local) }
if ($Build) { $devArgs += '--build' }
& node @devArgs
exit $LASTEXITCODE
