[CmdletBinding()]
param(
    [switch] $SelfTest,
    [switch] $Full,
    [ValidateRange(1,10)] [int] $Connections = 10,
    [switch] $UseFile,
    [switch] $SaveCredential,
    [switch] $UseSaved,
    [switch] $ForgetCredential,
    [ValidateSet(563,443)] [int] $Port = 563,
    [ValidatePattern('^[a-zA-Z0-9][a-zA-Z0-9.+_-]*$')] [string] $Group = 'comp.lang.java.programmer',
    [string] $Nzb
)
$ErrorActionPreference = 'Stop'
if ($Full -and !$Nzb -and !$SelfTest) { throw 'Supply -Nzb with -Full.' }
if (@($SaveCredential,$UseSaved,$ForgetCredential,$UseFile,$SelfTest | Where-Object { $_.IsPresent }).Count -gt 1) {
    throw 'Choose only one credential or test mode.'
}
if ($SaveCredential -or $UseSaved -or $ForgetCredential) {
    if ([Environment]::OSVersion.Platform -ne [PlatformID]::Win32NT) { throw 'Saved credentials require Windows.' }
    Add-Type -AssemblyName System.Security
    $folder = Join-Path $env:LOCALAPPDATA 'NewsLazerMobile'
    $store = Join-Path $folder 'eweka.dpapi'
    if ($ForgetCredential) {
        if (Test-Path -LiteralPath $store -PathType Leaf) { Remove-Item -LiteralPath $store }
        Write-Host 'No saved Eweka login remains in this profile.'
        return
    }
    if ($SaveCredential) {
        $username = (Read-Host 'Eweka username').Trim()
        $secret = Read-Host 'Eweka password' -AsSecureString
        if (!$username -or !$secret.Length) { throw 'Both fields are required.' }
        $ptr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secret)
        try {
            $data = [Text.Encoding]::UTF8.GetBytes($username + [char]10 + [Runtime.InteropServices.Marshal]::PtrToStringBSTR($ptr))
            $blob = [Security.Cryptography.ProtectedData]::Protect($data,$null,'CurrentUser')
            New-Item -ItemType Directory -Force -Path $folder | Out-Null
            [IO.File]::WriteAllBytes($store,$blob)
        } finally {
            [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr)
            $secret.Dispose()
            if ($data) { [Array]::Clear($data,0,$data.Length) }
        }
        Write-Host 'Saved encrypted Eweka login for this Windows user. Run with -UseSaved to test.'
        return
    }
    if (!(Test-Path -LiteralPath $store -PathType Leaf)) { throw 'Run -SaveCredential first under this Windows account.' }
}
$jdk = @($env:JAVA_HOME, "$env:ProgramFiles\Android\Android Studio\jbr") |
    Where-Object { $_ -and (Test-Path -LiteralPath "$_\bin\javac.exe") } |
    Select-Object -First 1
if (-not $jdk) {
    $jdk = Split-Path -Parent (Split-Path -Parent (Get-Command javac.exe -ErrorAction Stop).Source)
}
$src = Join-Path $PSScriptRoot 'app\src\main\java\org\newslazer\mobile'
$classes = Join-Path $PSScriptRoot 'build\eweka-check'
New-Item -ItemType Directory -Force -Path $classes | Out-Null
$compiler = "$jdk\bin\javac.exe"
$legacy = "$env:ProgramFiles\Android\jdk\jdk-8.0.302.8-hotspot\jdk8u302-b08\bin\javac.exe"
if (Test-Path -LiteralPath $legacy) { $compiler = $legacy }
$classpath = "$classes;$PSScriptRoot\app\libs\*"
$sources = 'Nntp','NntpPool','Nzb','Yenc','Download','Staging','Par2','Archives','Packed' | ForEach-Object { "$src\$_.java" }
& $compiler -encoding UTF-8 -cp $classpath -d $classes $sources "$PSScriptRoot\tools\EwekaCheck.java"
if ($LASTEXITCODE) { throw 'Compilation failed. A JDK 8 or newer is required.' }
$mode = 'prompt'
if ($UseFile) { $mode = 'file' }
if ($UseSaved) { $mode = 'stdin' }
if ($SelfTest) { $mode = 'offline' }
$options = @($mode, "$Port", $Group, (Join-Path $PSScriptRoot 'eweka.local.txt'))
if ($Nzb -and !$SelfTest) { $options += (Resolve-Path -LiteralPath $Nzb).Path }
if ($Full) { $options += 'full', "$Connections" }
if ($UseSaved) {
    $data = [Security.Cryptography.ProtectedData]::Unprotect([IO.File]::ReadAllBytes($store),$null,'CurrentUser')
    $previousEncoding = $OutputEncoding
    try {
        $OutputEncoding = [Text.UTF8Encoding]::new($false)
        [Text.Encoding]::UTF8.GetString($data) | & "$jdk\bin\java.exe" -cp $classpath org.newslazer.mobile.EwekaCheck @options
    } finally {
        $OutputEncoding = $previousEncoding
        [Array]::Clear($data,0,$data.Length)
    }
} else {
    & "$jdk\bin\java.exe" -cp $classpath org.newslazer.mobile.EwekaCheck @options
}
if ($LASTEXITCODE) { exit $LASTEXITCODE }
