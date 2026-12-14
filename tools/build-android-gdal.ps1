# 固定版本交叉构建 Android arm64 的海图依赖。
[CmdletBinding()]
param(
    [string] $Ndk = 'D:/Android/SDK/ndk/27.3.13750724',
    [string] $CMake = 'D:/Android/SDK/cmake/3.22.1/bin/cmake.exe',
    [string] $HostSqlite = 'D:/OSGeo4W/bin/sqlite3.exe',
    [ValidateRange(1, 64)] [int] $Jobs = [Math]::Min(16, [Environment]::ProcessorCount)
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$project = Split-Path -Parent $PSScriptRoot
$dependencies = Join-Path $project 'build/android-deps'
$prefix = (Join-Path $dependencies 'prefix').Replace('\', '/')
$work = Join-Path $dependencies 'work'
$archives = Join-Path $work 'archives'
$sources = Join-Path $work 'src'
$toolchain = Join-Path $Ndk 'build/cmake/android.toolchain.cmake'
$ndkInfo = Join-Path $Ndk 'source.properties'
$ninja = Join-Path (Split-Path -Parent $CMake) 'ninja.exe'
foreach ($tool in @($CMake, $ninja, $toolchain, $ndkInfo, $HostSqlite)) {
    if (-not (Test-Path -LiteralPath $tool -PathType Leaf)) { throw "找不到构建所需文件 $tool" }
}
$ndkRevision = [regex]::Match([IO.File]::ReadAllText($ndkInfo), '(?m)^Pkg\.Revision\s*=\s*([\d.]+)').Groups[1].Value
if (-not $ndkRevision) { throw "无法从 $ndkInfo 读取 NDK 版本" }
foreach ($folder in @($prefix, $archives, $sources)) {
    New-Item -ItemType Directory -Path $folder -Force | Out-Null
}

# 归档文件的校验值可用于检测错误响应和损坏的下载。
$packages = @(
    @('sqlite-amalgamation-3470200', 'zip', 'https://sqlite.org/2024/sqlite-amalgamation-3470200.zip',
        'AA73D8748095808471DEAA8E6F34AA700E37F2F787F4425744F53FDD15A89C40'),
    @('geos-3.13.1', 'tar.bz2', 'https://download.osgeo.org/geos/geos-3.13.1.tar.bz2',
        'DF2C50503295F325E7C8D7B783ACA8BA4773919CDE984193850CF9E361DFD28C'),
    @('proj-9.5.1', 'tar.gz', 'https://download.osgeo.org/proj/proj-9.5.1.tar.gz',
        'A8395F9696338FFD46B0FEB603EDBB730FAD6746FBA77753C77F7F997345E3D3'),
    @('gdal-3.12.3', 'tar.xz', 'https://download.osgeo.org/gdal/3.12.3/gdal-3.12.3.tar.xz',
        '398A5A32EE6E75040598A7F8E895126A8225118317F272D715867C844F932848'),
    @('libpng-1.6.47', 'tar.gz', 'https://codeload.github.com/pnggroup/libpng/tar.gz/refs/tags/v1.6.47',
        '631A4C58EA6C10C81F160C4B21FA8495B715D251698EBC2552077E8450F30454')
)

# 外部工具失败时停止，避免继续安装不完整的库。
function Invoke-NativeChecked {
    param([string] $Program, [string[]] $Arguments)
    & $Program @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "$Program 退出码为 $LASTEXITCODE，参数：$($Arguments -join ' ')"
    }
}

# 只在校验成功后解包。完成标记保证中断后重新提取未完成的源码。
foreach ($package in $packages) {
    $folder, $extension, $url, $hash = $package
    $archive = Join-Path $archives "$folder.$extension"
    $signature = if (Test-Path -LiteralPath $archive -PathType Leaf) {
        (Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash
    }
    if ($signature -ne $hash) {
        Invoke-NativeChecked 'curl.exe' @('--fail', '--location', '--silent', '--show-error',
            '--retry', '2', '--output', $archive, $url)
        if ((Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash -ne $hash) {
            throw "$archive 的 SHA-256 不匹配"
        }
    }

    $source = Join-Path $sources $folder
    $unpacked = Join-Path $source '.mapboxenc-unpacked'
    if (-not (Test-Path -LiteralPath $unpacked -PathType Leaf)) {
        Invoke-NativeChecked 'tar.exe' @('-xf', $archive, '-C', $sources)
        if (-not (Test-Path -LiteralPath $source -PathType Container)) {
            throw "$archive 缺少 $folder 源码目录"
        }
        New-Item -ItemType File -Path $unpacked -Force | Out-Null
    }
}

$common = @(
    '-G', 'Ninja', "-DCMAKE_MAKE_PROGRAM=$ninja", "-DCMAKE_TOOLCHAIN_FILE=$toolchain",
    '-DCMAKE_BUILD_TYPE=Release', "-DCMAKE_INSTALL_PREFIX=$prefix", "-DCMAKE_PREFIX_PATH=$prefix",
    "-DCMAKE_FIND_ROOT_PATH=$prefix", '-DCMAKE_INSTALL_LIBDIR=lib',
    '-DANDROID_ABI=arm64-v8a', '-DANDROID_PLATFORM=android-26', '-DANDROID_STL=c++_shared',
    '-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON', '-DCMAKE_POSITION_INDEPENDENT_CODE=ON',
    '-DBUILD_SHARED_LIBS=OFF', '-DBUILD_TESTING=OFF'
)

# 不同依赖各用自己的构建目录，把产物安装到同一前缀。
function Build-Library {
    param([string] $Name, [string] $Source, [string[]] $Options)
    $build = Join-Path $work "cmake/$ndkRevision/$Name"
    Write-Host "构建 $Name"
    Invoke-NativeChecked $CMake (@('-S', $Source, '-B', $build) + $common + $Options)
    Invoke-NativeChecked $CMake @('--build', $build, '--parallel', "$Jobs")
    Invoke-NativeChecked $CMake @('--install', $build)
}

# SQLite 发布包只有 C 源码。Windows sqlite3 仅用于生成目标 PROJ 数据库。
$sqliteSource = Join-Path $sources 'sqlite-amalgamation-3470200'
$sqliteProject = @'
cmake_minimum_required(VERSION 3.22)
project(AndroidSqlite LANGUAGES C)
add_library(sqlite3 STATIC sqlite3.c)
target_compile_definitions(sqlite3 PRIVATE
    SQLITE_ENABLE_COLUMN_METADATA SQLITE_ENABLE_RTREE SQLITE_OMIT_LOAD_EXTENSION)
install(TARGETS sqlite3 ARCHIVE DESTINATION lib)
install(FILES sqlite3.h sqlite3ext.h DESTINATION include)
'@
[IO.File]::WriteAllText((Join-Path $sqliteSource 'CMakeLists.txt'), $sqliteProject, [Text.UTF8Encoding]::new($false))
Build-Library 'sqlite' $sqliteSource @()
Build-Library 'geos' (Join-Path $sources 'geos-3.13.1') @(
    '-DBUILD_BENCHMARKS=OFF', '-DBUILD_DOCUMENTATION=OFF', '-DBUILD_GEOSOP=OFF'
)
Build-Library 'proj' (Join-Path $sources 'proj-9.5.1') @(
    '-DBUILD_APPS=OFF', '-DENABLE_CURL=OFF', '-DENABLE_TIFF=OFF',
    "-DEXE_SQLITE3=$HostSqlite", "-DSQLite3_INCLUDE_DIR=$prefix/include",
    "-DSQLite3_LIBRARY=$prefix/lib/libsqlite3.a"
)
Build-Library 'png' (Join-Path $sources 'libpng-1.6.47') @(
    '-DPNG_SHARED=OFF', '-DPNG_STATIC=ON', '-DPNG_TESTS=OFF', '-DPNG_TOOLS=OFF'
)
Build-Library 'gdal' (Join-Path $sources 'gdal-3.12.3') @(
    '-DBUILD_APPS=OFF', '-DBUILD_PYTHON_BINDINGS=OFF', '-DBUILD_JAVA_BINDINGS=OFF',
    '-DBUILD_CSHARP_BINDINGS=OFF',
    '-DGDAL_OBJECT_LIBRARIES_POSITION_INDEPENDENT_CODE=ON',
    '-DGDAL_USE_EXTERNAL_LIBS=OFF', '-DGDAL_BUILD_OPTIONAL_DRIVERS=OFF',
    '-DOGR_BUILD_OPTIONAL_DRIVERS=OFF', '-DOGR_ENABLE_DRIVER_S57=ON',
    '-DGDAL_ENABLE_DRIVER_PNG=ON', '-DGDAL_USE_GEOS=ON', '-DGDAL_USE_SQLITE3=ON',
    '-DGDAL_USE_PNG=ON', '-DGDAL_USE_ZLIB=ON',
    "-DSQLite3_INCLUDE_DIR=$prefix/include", "-DSQLite3_LIBRARY=$prefix/lib/libsqlite3.a"
)

# 检查交给 JNI 构建的库与运行数据是否齐全。
foreach ($installed in @('lib/cmake/gdal/GDALConfig.cmake', 'lib/libgdal.a',
    'share/gdal/s57objectclasses.csv', 'share/gdal/s57attributes.csv', 'share/proj/proj.db')) {
    if (-not (Test-Path -LiteralPath (Join-Path $prefix $installed) -PathType Leaf)) {
        throw "安装缺少 $installed"
    }
}
Write-Host "Android arm64 GDAL 依赖位于 $prefix"
