param([switch]$ServeOnly)
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$names = @('LUMINANTS_MICROSOFT_CLIENT_ID', 'LUMINANTS_MICROSOFT_REDIRECT_URI', 'LUMINANTS_MICROSOFT_CLIENT_SECRET')
$previous = @{}
foreach ($name in $names) { $previous[$name] = [Environment]::GetEnvironmentVariable($name, 'Process') }
Push-Location $projectRoot
$code = 1
try {
  if (Test-Path '.env') {
    Get-Content '.env' | ForEach-Object {
      if ($_ -match '^(LUMINANTS_MICROSOFT_CLIENT_ID|LUMINANTS_MICROSOFT_REDIRECT_URI)=(.*)$') {
        [Environment]::SetEnvironmentVariable($Matches[1], $Matches[2], 'Process')
      }
    }
  }
  Remove-Item Env:\LUMINANTS_MICROSOFT_CLIENT_SECRET -ErrorAction SilentlyContinue
  $mockPort = if ($env:LUMINANTS_MOCK_PORT) { $env:LUMINANTS_MOCK_PORT } else { '8765' }
  $fixture = if ($env:LUMINANTS_MOCK_FIXTURE) { $env:LUMINANTS_MOCK_FIXTURE } else { 'manifest.json' }
  $mode = if ($ServeOnly) { '--serve-only' } else { '--serve' }
  python scripts/prepare_mock.py $mockPort $mode --fixture $fixture
  $code = $LASTEXITCODE
} finally {
  foreach ($name in $names) { [Environment]::SetEnvironmentVariable($name, $previous[$name], 'Process') }
  Pop-Location
}
exit $code
