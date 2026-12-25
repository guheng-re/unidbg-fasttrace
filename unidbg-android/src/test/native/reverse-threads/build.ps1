param([string]$Ndk = 'D:\AndroidSDK\ndk\27.0.12077973')
$ErrorActionPreference = 'Stop'
$clang = Join-Path $Ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe'
if (-not (Test-Path -LiteralPath $clang)) { throw "找不到编译器: $clang" }
$output = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..\resources\reverse-threads'))
$temporary = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..\..\..\target\reverse-threads-temp'))
New-Item -ItemType Directory -Path $temporary -Force | Out-Null
$oldTemp = $env:TEMP
$oldTmp = $env:TMP
$env:TEMP = $temporary
$env:TMP = $temporary
try {
    foreach ($abi in @('armeabi-v7a', 'arm64-v8a')) {
        $directory = Join-Path $output $abi
        New-Item -ItemType Directory -Path $directory -Force | Out-Null
        $target = if ($abi -eq 'arm64-v8a') { 'aarch64-linux-android23' } else { 'armv7a-linux-androideabi23' }
        $arguments = @("--target=$target", '-shared', '-fPIC', '-nostdlib', '-O1', '-fno-stack-protector',
            '-fno-unwind-tables', '-fno-asynchronous-unwind-tables', '-Wl,--hash-style=both',
            '-Wl,--no-undefined', '-Wl,--pack-dyn-relocs=none', '-Wl,-z,max-page-size=4096',
            '-Wl,-soname,libreverse_threads.so',
            (Join-Path $PSScriptRoot 'trace_threads.c'), '-lc',
            '-o', (Join-Path $directory 'libreverse_threads.so'))
        if ($abi -eq 'armeabi-v7a') { $arguments += '-marm' }
        # -nostdlib 下不链 libatomic：aarch64 原子操作改用内联 LL/SC，避免未定义符号。
        if ($abi -eq 'arm64-v8a') { $arguments += '-mno-outline-atomics' }
        & $clang @arguments
        if ($LASTEXITCODE -ne 0) { throw "线程样本编译失败: $abi" }
    }
} finally { $env:TEMP = $oldTemp; $env:TMP = $oldTmp }
Write-Output "构建完成: $output"