param(
    [string[]]$Abis = @('arm64-v8a','armeabi-v7a','x86_64','x86'),
    [Parameter(Mandatory)][string]$Ndk,
    [string]$Cargo = 'cargo',
    [string]$Toolchain
)

$ErrorActionPreference='Stop'
$root=Split-Path $PSScriptRoot -Parent
$native=Join-Path $root 'native/yggdrasil'
$tools=Join-Path (Resolve-Path -LiteralPath $Ndk).Path 'toolchains/llvm/prebuilt/windows-x86_64/bin'
$targets=@{
    'arm64-v8a'=@('aarch64-linux-android','aarch64-linux-android')
    'armeabi-v7a'=@('armv7-linux-androideabi','armv7a-linux-androideabi')
    'x86_64'=@('x86_64-linux-android','x86_64-linux-android')
    'x86'=@('i686-linux-android','i686-linux-android')
}
$env:CARGO_TARGET_DIR=Join-Path $root 'build/yggdrasil-target'
$env:CFLAGS='-fPIC'
$env:CXXFLAGS='-fPIC'
$env:RUSTFLAGS='-C link-arg=-Wl,-z,max-page-size=16384'
foreach($abi in $Abis) {
    if(!$targets.ContainsKey($abi)) {throw "Unknown Android ABI $abi"}
    $target,$clangPrefix=$targets[$abi]
    $linker=Join-Path $tools "$($clangPrefix)29-clang.cmd"
    if(!(Test-Path -LiteralPath $linker)) {throw "Android NDK compiler is missing for $abi"}
    $variable=$target.Replace('-','_')
    Set-Item "Env:CARGO_TARGET_$($variable.ToUpperInvariant())_LINKER" $linker
    Set-Item "Env:CC_$variable" $linker
    Set-Item "Env:AR_$variable" (Join-Path $tools 'llvm-ar.exe')
    $arguments=@('build','--release','--manifest-path',(Join-Path $native 'Cargo.toml'),'--target',$target)
    if(Test-Path -LiteralPath (Join-Path $native 'Cargo.lock')) {$arguments+='--locked'}
    if($Toolchain) {
        $rustup=Join-Path (Split-Path -Parent $Cargo) 'rustup.exe'
        & $rustup run $Toolchain cargo @arguments
    } else {
        & $Cargo @arguments
    }
    if($LASTEXITCODE) {throw "Yggdrasil build failed for $abi"}
    $binary=Join-Path $env:CARGO_TARGET_DIR "$target/release/libsubmarine_ygg.so"
    $out=Join-Path $root "app/build/generated/yggdrasil/jniLibs/$abi"
    $null=New-Item -ItemType Directory -Force -Path $out
    Copy-Item -LiteralPath $binary -Destination $out
}
