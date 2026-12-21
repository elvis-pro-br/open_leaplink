param([string]$Distribution = 'Ubuntu')
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$stage = Join-Path $env:LOCALAPPDATA 'Temp\leaplink-c10-build'
$dist = Join-Path $projectRoot 'dist'
New-Item -ItemType Directory -Path $stage,$dist -Force | Out-Null
function Assert-Exit([string]$Action) {
    if ($LASTEXITCODE -ne 0) { throw "$Action failed (exit $LASTEXITCODE)" }
}
# Build on the WSL filesystem; H: is not automatically mounted in this setup.
& tar.exe -czf (Join-Path $stage 'source.tar.gz') --exclude=build --exclude=.gradle `
    --exclude=.kotlin --exclude=.cxx --exclude=dist --exclude=third_party --exclude=external `
    -C (Split-Path -Parent $projectRoot) (Split-Path -Leaf $projectRoot)
Assert-Exit 'Source archive'
$stageLinux = (& wsl -d $Distribution --cd / --exec wslpath -a $stage).Trim()
Assert-Exit 'Temporary path conversion'
$linuxRoot = '/var/tmp/leaplink-c10-build'
& wsl -d $Distribution --cd / --exec mkdir -p $linuxRoot
Assert-Exit 'Build directory'
& wsl -d $Distribution --cd / --exec tar xzf "$stageLinux/source.tar.gz" -C $linuxRoot
Assert-Exit 'Source extraction'
$linuxProject = "$linuxRoot/$(Split-Path -Leaf $projectRoot)"
$previousErrorAction = $ErrorActionPreference
try {
    # Native stderr includes normal compiler warnings. Exit codes determine failure.
    $ErrorActionPreference = 'Continue'
    & wsl -d $Distribution --cd / --exec bash "$linuxProject/scripts/setup-linux-build.sh" 2>&1 |
        Tee-Object -FilePath (Join-Path $dist 'setup.log')
    Assert-Exit 'Native dependency setup'
    & wsl -d $Distribution --cd / --exec env ANDROID_HOME=/var/tmp/leaplink-tools/android-sdk `
        bash "$linuxProject/scripts/build-c10-test.sh" :app:testDebugUnitTest :app:lintDebug 2>&1 |
        Tee-Object -FilePath (Join-Path $dist 'build.log')
    Assert-Exit 'APK build, unit tests and lint'
} finally {
    $ErrorActionPreference = $previousErrorAction
}
foreach ($artifact in 'LeapLink-C10-0.3.8-usb-aosp-testkey-arm64.apk','signature.txt','apk-info.txt','SHA256SUMS') {
    & wsl -d $Distribution --cd / --exec cp "$linuxProject/dist/$artifact" "$stageLinux/$artifact"
    Assert-Exit "Export $artifact"
    Copy-Item -LiteralPath (Join-Path $stage $artifact) -Destination $dist -Force
}
Write-Output (Join-Path $dist 'LeapLink-C10-0.3.8-usb-aosp-testkey-arm64.apk')
exit 0
