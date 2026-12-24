param(
    [string]$NdkRoot = $env:ANDROID_NDK_ROOT
)
$ErrorActionPreference = 'Stop'
if (-not $NdkRoot) {
    throw 'Specify -NdkRoot (NDK r17c directory) or set ANDROID_NDK_ROOT.'
}
$ndkBuild = Join-Path $NdkRoot 'ndk-build.cmd'
if (-not (Test-Path -LiteralPath $ndkBuild)) {
    $ndkBuild = Join-Path $NdkRoot 'ndk-build'
}
if (-not (Test-Path -LiteralPath $ndkBuild)) {
    throw "ndk-build not found under $NdkRoot"
}
$repo = Split-Path -Parent $PSScriptRoot
$native = Join-Path $repo 'app/src/liteWasm/cpp/cmg'
$buildRoot = Join-Path ([System.IO.Path]::GetTempPath()) 'yspcmg-build'
$profiles = @(
    @{ Abi = 'armeabi-v7a'; Platform = 'android-14' },
    @{ Abi = 'arm64-v8a'; Platform = 'android-21' },
    @{ Abi = 'x86'; Platform = 'android-14' }
)
foreach ($profile in $profiles) {
    $abi = $profile.Abi
    $outRoot = Join-Path $buildRoot $abi
    & $ndkBuild "NDK_PROJECT_PATH=$native" "APP_BUILD_SCRIPT=$native/Android.mk" "NDK_APPLICATION_MK=$native/Application.mk" "APP_ABI=$abi" "APP_PLATFORM=$($profile.Platform)" "NDK_TOOLCHAIN_VERSION=clang" "NDK_OUT=$outRoot/obj" "NDK_LIBS_OUT=$outRoot/libs" -j4
    if ($LASTEXITCODE -ne 0) {
        throw "Native build failed: $abi"
    }
    $target = Join-Path $repo "app/src/liteWasm/jniLibs/$abi"
    New-Item -ItemType Directory -Force -Path $target | Out-Null
    Copy-Item -LiteralPath "$outRoot/libs/$abi/libyspcmg.so" -Destination "$target/libyspcmg.so" -Force
    $hash = (Get-FileHash "$target/libyspcmg.so" -Algorithm SHA256).Hash
    $size = (Get-Item "$target/libyspcmg.so").Length
    Write-Host "$abi $size $hash"
}
