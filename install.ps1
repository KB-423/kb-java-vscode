$ErrorActionPreference = "Stop"

$Root = $PSScriptRoot

Push-Location $Root
try {
    Set-Location (Join-Path $Root "server")
    .\gradlew.bat packageVsix
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    Set-Location (Join-Path $Root "extensions")
    foreach ($ext in @("kb-workspace", "kb-java", "kb-gradle", "kb-maven")) {
        $vsix = Join-Path $ext "$ext-0.1.0.vsix"
        if (-not (Test-Path -Path $vsix -PathType Leaf)) {
            [Console]::Error.WriteLine("VSIX not found: $vsix")
            exit 1
        }
        code --install-extension $vsix --force
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    }
}
finally {
    Pop-Location
}
