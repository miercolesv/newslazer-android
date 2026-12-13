[CmdletBinding()]
param(
    [string] $SdkRoot,
    [string] $JavaHome,
    [string] $BuildToolsVersion,
    [int] $CompileSdk
)

$ErrorActionPreference = 'Stop'

function Invoke-BuildTool {
    param([string] $Executable, [string[]] $ToolArguments)
    & $Executable @ToolArguments
    if ($LASTEXITCODE -ne 0) {
        throw "$(Split-Path -Leaf $Executable) exited with code $LASTEXITCODE."
    }
}

if (-not $SdkRoot) {
    $SdkRoot = @(
        $env:ANDROID_HOME
        $env:ANDROID_SDK_ROOT
        "$env:LOCALAPPDATA\Android\Sdk"
        "${env:ProgramFiles(x86)}\Android\android-sdk"
    ) | Where-Object { $_ -and [IO.Directory]::Exists($_) } |
        Select-Object -First 1
}
if (-not $SdkRoot) {
    throw 'Android SDK not found. Set ANDROID_HOME or pass -SdkRoot.'
}
$SdkRoot = (Resolve-Path -LiteralPath $SdkRoot).Path

if (-not $JavaHome) {
    $JavaHome = $env:JAVA_HOME
}
if (-not $JavaHome -and (Get-Command javac.exe -ErrorAction SilentlyContinue)) {
    $JavaHome = Split-Path -Parent (Split-Path -Parent (Get-Command javac.exe).Source)
}
if (-not $JavaHome) {
    $JavaHome = "$env:ProgramFiles\Android\Android Studio\jbr"
}
if (-not (Test-Path -LiteralPath "$JavaHome\bin\javac.exe" -PathType Leaf)) {
    throw 'JDK not found. Set JAVA_HOME or pass -JavaHome.'
}
$JdkBin = (Resolve-Path -LiteralPath "$JavaHome\bin").Path

if (-not $BuildToolsVersion) {
    $BuildToolsVersion = Get-ChildItem -LiteralPath "$SdkRoot\build-tools" -Directory |
        Where-Object { $_.Name -match '^\d+\.\d+\.\d+$' } |
        Sort-Object -Property { [version] $_.Name } -Descending |
        Select-Object -First 1 -ExpandProperty Name
}
$BuildTools = "$SdkRoot\build-tools\$BuildToolsVersion"
$Module = [IO.File]::ReadAllText((Join-Path $PSScriptRoot 'app\build.gradle'))
if (!$CompileSdk) {
    $CompileSdk = [regex]::Match($Module, '(?m)^\s*compileSdk\s+(\d+)\s*$').Groups[1].Value
    if (!$CompileSdk) { throw 'Expected literal compileSdk in app/build.gradle.' }
}
$PlatformJar = "$SdkRoot\platforms\android-$CompileSdk\android.jar"
if (!(Test-Path -LiteralPath $PlatformJar)) {
    $PlatformJar = "$SdkRoot\platforms\android-$CompileSdk.0\android.jar"
}
foreach ($required in @(
    $PlatformJar, "$BuildTools\aapt2.exe", "$BuildTools\zipalign.exe",
    "$BuildTools\lib\d8.jar", "$BuildTools\lib\apksigner.jar"
)) {
    if (-not (Test-Path -LiteralPath $required -PathType Leaf)) {
        throw "Required Android SDK file missing: $required"
    }
}

$Main = Join-Path $PSScriptRoot 'app\src\main'
$Manifest = Join-Path $Main 'AndroidManifest.xml'
[xml] $ManifestXml = [IO.File]::ReadAllText($Manifest)
# AGP 9 requires the SDK levels in the module DSL. Pass those values to aapt2 too.

$MinSdk = [regex]::Match($Module, '(?m)^\s*minSdk\s+(\d+)\s*$').Groups[1].Value
$TargetSdk = [regex]::Match($Module, '(?m)^\s*targetSdk\s+(\d+)\s*$').Groups[1].Value
$ApplicationId = [regex]::Match($Module, "(?m)^\s*applicationId\s+'([^']+)'\s*$").Groups[1].Value
if (!$MinSdk -or !$TargetSdk -or !$ApplicationId) {
    throw 'Expected literal minSdk, targetSdk and applicationId in app/build.gradle.'
}

$Build = Join-Path $PSScriptRoot 'build'
$Work = Join-Path $Build ('temp-' + [guid]::NewGuid().ToString('N'))
$Classes = Join-Path $Work 'classes'
$Generated = Join-Path $Work 'generated'
$Dex = Join-Path $Work 'dex'
$OutputApk = Join-Path $Build 'NewsLazer.apk'
$DebugKey = Join-Path $Build 'debug.keystore'
$CompiledResources = Join-Path $Work 'resources.zip'
$UnsignedApk = Join-Path $Work 'unsigned.apk'
$AlignedApk = Join-Path $Work 'aligned.apk'
$SignedApk = Join-Path $Work 'NewsLazer.apk'
$ClassJar = Join-Path $Work 'classes.jar'

New-Item -ItemType Directory -Force -Path $Classes, $Generated, $Dex | Out-Null
try {
    Write-Host "Building with Android API $CompileSdk and Build Tools $BuildToolsVersion"
    Invoke-BuildTool "$BuildTools\aapt2.exe" @(
        'compile', '--dir', "$Main\res", '-o', $CompiledResources
    )
    $ManifestXml.manifest.SetAttribute("package", $ApplicationId)
    $Manifest = Join-Path $Work "AndroidManifest.xml"
    $ManifestXml.Save($Manifest)
    $LinkArguments = @(
        'link', '-o', $UnsignedApk, '-I', $PlatformJar, '--manifest', $Manifest,
        '--min-sdk-version', $MinSdk, '--target-sdk-version', $TargetSdk,
        '--java', $Generated
    )
    if (Test-Path -LiteralPath "$Main\assets" -PathType Container) {
        $LinkArguments += @('-A', "$Main\assets")
    }
    Invoke-BuildTool "$BuildTools\aapt2.exe" ($LinkArguments + $CompiledResources)

    $Sources = @(Get-ChildItem -LiteralPath "$Main\java", $Generated -Recurse -Filter '*.java' -File)
    if ($Sources.Count -eq 0) {
        throw 'No Java sources found.'
    }
    $Libraries = @(Get-ChildItem "$PSScriptRoot\app\libs\*.jar" -ErrorAction SilentlyContinue | Select-Object -ExpandProperty FullName)
    Add-Type -AssemblyName System.IO.Compression, System.IO.Compression.FileSystem
$Compiler = "$JavaHome\bin\javac.exe"
$Options = @('--release','8','-Xlint:-options','-encoding','UTF-8')
# Prefer the Java 8 compiler when installed alongside Android Studio on this host.
$Legacy = "$env:ProgramFiles\Android\jdk\jdk-8.0.302.8-hotspot\jdk8u302-b08\bin\javac.exe"
if (Test-Path -LiteralPath $Legacy) {
    $Compiler = $Legacy
    $Options = @('-encoding','UTF-8')
}
    Invoke-BuildTool $Compiler ($Options + @(
        '-classpath', ((@($PlatformJar) + $Libraries) -join ';'), '-d', $Classes
    ) + @($Sources.FullName))
    Invoke-BuildTool "$JdkBin\jar.exe" @('cf', $ClassJar, '-C', $Classes, '.')
    Invoke-BuildTool "$JdkBin\java.exe" (@(
        '-cp', "$BuildTools\lib\d8.jar", 'com.android.tools.r8.D8',
        '--lib', $PlatformJar, '--min-api', $MinSdk, '--output', $Dex, $ClassJar
    ) + $Libraries)

    Add-Type -AssemblyName System.IO.Compression, System.IO.Compression.FileSystem
    $Archive = [IO.Compression.ZipFile]::Open($UnsignedApk, [IO.Compression.ZipArchiveMode]::Update)
    try {
        foreach ($DexFile in Get-ChildItem -LiteralPath $Dex -Filter 'classes*.dex' -File) {
            [IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
                $Archive, $DexFile.FullName, $DexFile.Name, [IO.Compression.CompressionLevel]::NoCompression
            ) | Out-Null
        }
    } finally {
        $Archive.Dispose()
    }
    Invoke-BuildTool "$BuildTools\zipalign.exe" @('-f', '4', $UnsignedApk, $AlignedApk)

    if (-not (Test-Path -LiteralPath $DebugKey -PathType Leaf)) {
        Invoke-BuildTool "$JdkBin\keytool.exe" @(
            '-genkeypair', '-keystore', $DebugKey, '-storetype', 'PKCS12',
            '-storepass', 'android', '-keypass', 'android', '-alias', 'androiddebugkey',
            '-keyalg', 'RSA', '-keysize', '2048', '-validity', '10000',
            '-dname', 'CN=Android Debug,O=Android,C=US'
        )
    }
    Invoke-BuildTool "$JdkBin\java.exe" @(
        '-jar', "$BuildTools\lib\apksigner.jar", 'sign', '--ks', $DebugKey,
        '--ks-key-alias', 'androiddebugkey', '--ks-pass', 'pass:android',
        '--key-pass', 'pass:android', '--out', $SignedApk, $AlignedApk
    )
    Invoke-BuildTool "$JdkBin\java.exe" @(
        '-jar', "$BuildTools\lib\apksigner.jar", 'verify', '--verbose', $SignedApk
    )
    Invoke-BuildTool "$BuildTools\zipalign.exe" @('-c', '4', $SignedApk)
    Move-Item -LiteralPath $SignedApk -Destination $OutputApk -Force
    Write-Host "APK ready at $OutputApk"
} finally {
    $ResolvedWork = (Resolve-Path -LiteralPath $Work).Path
    if ($ResolvedWork.StartsWith("$Build\", [StringComparison]::OrdinalIgnoreCase)) {
        Remove-Item -LiteralPath $ResolvedWork -Recurse -Force
    }
}

