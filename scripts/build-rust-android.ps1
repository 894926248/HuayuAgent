#requires -Version 7.0
[CmdletBinding()]
param([string]$Workspace = (Split-Path $PSScriptRoot))
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$bin = "$env:LOCALAPPDATA\Android\Sdk\ndk\28.2.13676358\toolchains\llvm\prebuilt\windows-x86_64\bin"
$bridge = Join-Path (Split-Path $PSScriptRoot) 'android/core-bridge/src/main'
$triple = 'aarch64-linux-android'
$clang = (Resolve-Path "$bin\${triple}26-clang.cmd").Path

function Build-Artifact([string]$targetName, [string]$suffix, [string[]]$flags) {
    # Cargo wrappers can relocate target-dir; take paths from Cargo itself.
    $output = cargo build -p huayu-agent-ffi --release --message-format=json-render-diagnostics @flags
    if ($LASTEXITCODE) { throw "Cargo failed: $targetName" }
    $paths = @($output | ConvertFrom-Json | Where-Object {
        $_.reason -eq 'compiler-artifact' -and $_.target.name -eq $targetName
    } | ForEach-Object { $_.filenames } | Where-Object { $_.EndsWith($suffix) })
    if ($paths.Count -ne 1) { throw "Expected exactly one $targetName $suffix" }
    $paths[0]
}

Push-Location $Workspace
$names = 'CC_aarch64_linux_android','AR_aarch64_linux_android','CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER','RUSTFLAGS','CARGO_ENCODED_RUSTFLAGS'
$saved = @{}
foreach ($name in $names) { $saved[$name] = [Environment]::GetEnvironmentVariable($name) }
try {
    $generator = Build-Artifact 'uniffi-bindgen' '.exe' @('--features','bindgen','--bin','uniffi-bindgen')
    $env:CC_aarch64_linux_android = $clang
    $env:AR_aarch64_linux_android = "$bin\llvm-ar.exe"
    $env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = $clang
    $env:CARGO_ENCODED_RUSTFLAGS = $null
    $env:RUSTFLAGS = '-C link-arg=-Wl,-z,max-page-size=16384'
    $so = Build-Artifact 'huayu_agent_core' '.so' @('--lib','--target',$triple)
    $elf = & "$bin\llvm-readelf.exe" -h -l -d -W $so
    $loads = @($elf -match '^\s*LOAD\s')
    $needed = @($elf -match '\(NEEDED\)')
    if ($LASTEXITCODE -or !($elf -match 'Machine:\s+AArch64') -or !($elf -match 'Type:\s+DYN\b') -or
        !$loads.Count -or ($loads -notmatch '\s0x4000\s*$') -or !$needed.Count -or
        ($needed -notmatch '\[lib(dl|m|c)\.so\]\s*$')) { throw 'Invalid Android ELF header, LOAD alignment or dependencies' }
    $elf -match 'Type:|Machine:|^\s*LOAD\s|\(NEEDED\)'
    & $generator generate --library $so --language kotlin --config crates/ffi/uniffi.toml --out-dir "$bridge/java" --no-format
    if ($LASTEXITCODE) { throw 'UniFFI binding generation failed' }
    # Keep generated source stable under git diff --check.
    $binding = "$bridge/java/uniffi/huayu_agent_core/huayu_agent_core.kt"
    $text = [IO.File]::ReadAllText($binding) -replace '(?m)[ \t]+(?=\r?$)', ''
    [IO.File]::WriteAllText($binding, $text.TrimEnd() + "`n")
    $dest = New-Item -Force -ItemType Directory "$bridge/jniLibs/arm64-v8a"
    Copy-Item $so $dest.FullName -Force
    Get-FileHash "$dest/libhuayu_agent_core.so" -Algorithm SHA256 | Format-List
} finally {
    foreach ($name in $names) { [Environment]::SetEnvironmentVariable($name, $saved[$name]) }
    Pop-Location
}
