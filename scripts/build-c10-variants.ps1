param(
    [string]$Distribution = 'Ubuntu',
    [ValidateSet('release', 'debug')][string]$BuildType = 'release',
    # IDs a compilar; vazio = todos. Ex.: -AppId com.leapmotor.webbrowser
    [string[]]$AppId = @(),
    # Apenas para repetição local após setup validado na mesma sessão.
    [switch]$ReuseDependencies
)
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$stage = Join-Path $env:LOCALAPPDATA ('Temp\leaplink-c10-variants-' + (Get-Date -Format 'yyyyMMdd-HHmmss'))
$dist = Join-Path $projectRoot 'dist\whitelist'
New-Item -ItemType Directory -Path $stage,$dist -Force | Out-Null
function Assert-Exit([string]$Action) {
    if ($LASTEXITCODE -ne 0) { throw "$Action failed (exit $LASTEXITCODE)" }
}
# Mesmo esquema do build-c10-test.ps1: compila no sistema de arquivos do WSL.
# Requer as dependências nativas já preparadas por setup-linux-build.sh.
& tar.exe -czf (Join-Path $stage 'source.tar.gz') --exclude=build --exclude=.gradle `
    --exclude=.kotlin --exclude=.cxx --exclude=dist --exclude=third_party --exclude=external `
    -C (Split-Path -Parent $projectRoot) (Split-Path -Leaf $projectRoot)
Assert-Exit 'Source archive'
$stageLinux = (& wsl -d $Distribution --cd / --exec wslpath -a $stage).Trim()
Assert-Exit 'Temporary path conversion'
$linuxRoot = '/var/tmp/leaplink-c10-build'
# /var/tmp é limpo em boots; recria a raiz de extração (antes assumia existir).
& wsl -d $Distribution --cd / --exec mkdir -p $linuxRoot
Assert-Exit 'Source root'
& wsl -d $Distribution --cd / --exec tar xzf "$stageLinux/source.tar.gz" -C $linuxRoot
Assert-Exit 'Source extraction'
$linuxProject = "$linuxRoot/$(Split-Path -Leaf $projectRoot)"
$previousErrorAction = $ErrorActionPreference
try {
    $ErrorActionPreference = 'Continue'
    if (-not $ReuseDependencies) {
        & wsl -d $Distribution --cd / --exec bash "$linuxProject/scripts/setup-linux-build.sh" 2>&1 |
            Tee-Object -FilePath (Join-Path $dist 'setup.log')
        Assert-Exit 'Native dependency setup'
    }
    & wsl -d $Distribution --cd / --exec env ANDROID_HOME=/var/tmp/leaplink-tools/android-sdk `
        bash "$linuxProject/scripts/build-c10-variants.sh" $BuildType $AppId 2>&1 |
        Tee-Object -FilePath (Join-Path $dist 'build.log')
    Assert-Exit 'Variant builds'
} finally {
    $ErrorActionPreference = $previousErrorAction
}
& wsl -d $Distribution --cd / --exec cp -r "$linuxProject/dist/whitelist" "$stageLinux/whitelist"
Assert-Exit 'Export variants'
Copy-Item -Path (Join-Path $stage 'whitelist\*') -Destination $dist -Force
Get-ChildItem $dist -Filter *.apk | Select-Object Name, Length
exit 0
