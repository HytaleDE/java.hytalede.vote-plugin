param(
  [string]$ModsDir = $(Join-Path $env:APPDATA 'Hytale\UserData\Mods')
)

$ErrorActionPreference = 'Stop'

Write-Host "ModsDir: $ModsDir"

Push-Location $PSScriptRoot
try {
  Write-Host "Building (maven)..."
  mvn -q -DskipTests "-Dmaven.javadoc.skip=true" clean package
  if ($LASTEXITCODE -ne 0) {
    throw "mvn package failed with exit code $LASTEXITCODE"
  }

  $jars = Get-ChildItem -Path (Join-Path $PSScriptRoot 'target') -Filter '*.jar' -File |
    Where-Object {
      $_.Name -notlike '*original*' -and
      $_.Name -notlike '*-sources.jar' -and
      $_.Name -notlike '*-javadoc.jar'
    } |
    Sort-Object LastWriteTime -Descending

  if (-not $jars -or $jars.Count -lt 1) {
    throw "No jar found in target/ after build."
  }

  $jar = $jars[0].FullName
  Write-Host "Built jar: $jar"

  New-Item -ItemType Directory -Force -Path $ModsDir | Out-Null
  # Remove older versions to avoid classloading conflicts.
  Get-ChildItem -Path $ModsDir -Filter 'hytalede-vote-*.jar' -File -ErrorAction SilentlyContinue |
    Remove-Item -Force -ErrorAction SilentlyContinue

  $dest = Join-Path $ModsDir (Split-Path $jar -Leaf)
  Copy-Item -Force -Path $jar -Destination $dest

  Write-Host "Installed to: $dest"
} finally {
  Pop-Location
}
