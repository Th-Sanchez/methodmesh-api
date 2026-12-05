param(
    [string]$FeDir = ""
)

$ErrorActionPreference = "Stop"

$ApiDir = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
if ([string]::IsNullOrWhiteSpace($FeDir)) {
    $FeDir = (Resolve-Path (Join-Path $ApiDir "..\methodmesh-fe")).Path
}

$StaticDir = Join-Path $ApiDir "src\main\resources\static"
$DistDir = Join-Path $FeDir "dist"

Write-Host "[1/4] Building frontend in $FeDir..." -ForegroundColor Cyan
& npm.cmd --prefix $FeDir run build
if ($LASTEXITCODE -ne 0) {
    throw "Frontend build failed with exit code $LASTEXITCODE"
}

Write-Host "[2/4] Copying dist assets to $StaticDir..." -ForegroundColor Cyan
if (Test-Path $StaticDir) {
    Remove-Item -Recurse -Force $StaticDir
}
New-Item -ItemType Directory -Path $StaticDir | Out-Null
Copy-Item -Recurse -Force (Join-Path $DistDir "*") $StaticDir

try {
    Write-Host "[3/4] Packaging Spring Boot standalone JAR..." -ForegroundColor Cyan
    & mvn -f (Join-Path $ApiDir "pom.xml") -DskipTests package
    if ($LASTEXITCODE -ne 0) {
        throw "Maven package failed with exit code $LASTEXITCODE"
    }

    $BuiltJar = Get-ChildItem (Join-Path $ApiDir "target") -Filter "methodmesh-api-*.jar" |
        Where-Object { $_.Name -notlike "*.original" } |
        Select-Object -First 1

    if (-not $BuiltJar) {
        throw "Could not find packaged JAR in target/"
    }

    $OutJar = Join-Path $ApiDir "target\methodmesh-standalone.jar"
    Copy-Item -Force $BuiltJar.FullName $OutJar

    Write-Host "[4/4] Standalone JAR ready: $OutJar" -ForegroundColor Green
    Write-Host "Run from any Java project:  $PSScriptRoot\methodmesh.cmd ." -ForegroundColor Gray
} finally {
    if (Test-Path $StaticDir) {
        Remove-Item -Recurse -Force $StaticDir
    }
}
