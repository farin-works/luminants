param([switch]$ServeOnly)
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
Push-Location $projectRoot
$code = 1
try {
  $mockPort = if ($env:LUMINANTS_MOCK_PORT) { $env:LUMINANTS_MOCK_PORT } else { '8765' }
  $fixture = if ($env:LUMINANTS_MOCK_FIXTURE) { $env:LUMINANTS_MOCK_FIXTURE } else { 'manifest.json' }
  $mode = if ($ServeOnly) { '--serve-only' } else { '--serve' }
  python scripts/prepare_mock.py $mockPort $mode --fixture $fixture
  $code = $LASTEXITCODE
} finally {
  Pop-Location
}
exit $code
