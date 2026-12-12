param([string] $JavaHome = $env:JAVA_HOME)
$ErrorActionPreference = 'Stop'
if (-not $JavaHome) { $JavaHome = "$env:ProgramFiles\Android\Android Studio\jbr" }
$classes = Join-Path $PSScriptRoot "build\tests"
New-Item -ItemType Directory -Force -Path $classes | Out-Null
$sources = Get-ChildItem "$PSScriptRoot\app\src\main\java\org\newslazer\mobile\*.java","$PSScriptRoot\tests\*.java" |
    Where-Object { $_.Name -notin 'MainActivity.java','TransferService.java','SavedLogin.java' }
$Compiler = "$JavaHome\bin\javac.exe"
$Options = @('--release','8','-Xlint:-options','-encoding','UTF-8')
# Prefer the Java 8 compiler when installed alongside Android Studio on this host.
$Legacy = "$env:ProgramFiles\Android\jdk\jdk-8.0.302.8-hotspot\jdk8u302-b08\bin\javac.exe"
if (Test-Path -LiteralPath $Legacy) {
    $Compiler = $Legacy
    $Options = @('-encoding','UTF-8')
}
$classpath = "$classes;$PSScriptRoot\app\libs\*"
& $Compiler @Options -cp $classpath -d $classes $sources.FullName
if ($LASTEXITCODE) { throw 'Test compilation failed' }
foreach ($test in Get-ChildItem "$PSScriptRoot\tests\*Test.java") {
    $name = $test.BaseName
    if ($name -ne 'NzbTest') { $name = 'org.newslazer.mobile.' + $name }
    & "$JavaHome\bin\java.exe" -ea -cp $classpath $name
    if ($LASTEXITCODE) { throw "$name failed" }
}

