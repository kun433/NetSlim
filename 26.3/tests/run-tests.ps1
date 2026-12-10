# NetSlim offline tests
# Usage: powershell -ExecutionPolicy Bypass -File tests\run-tests.ps1

$ErrorActionPreference = 'Stop'

$Root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
$JdkDir = $env:NETSLIM_JDK
if ([string]::IsNullOrWhiteSpace($JdkDir)) { $JdkDir = 'C:\Program Files\Java\jdk-25' }
$Javac = Join-Path $JdkDir 'bin\javac.exe'
$Java  = Join-Path $JdkDir 'bin\java.exe'

if (-not (Test-Path $Javac)) { throw "javac not found: $Javac (set NETSLIM_JDK)" }

$libJars = @()
foreach ($dir in @((Join-Path $Root 'lib\compile'), (Join-Path $Root 'lib\server'))) {
    if (Test-Path $dir) { $libJars += Get-ChildItem $dir -Filter *.jar | ForEach-Object { $_.FullName } }
}
if ($libJars.Count -eq 0) { throw 'No jars found in lib' }
$Classpath = $libJars -join ';'

$Out = Join-Path $Root 'tests\build'
if (Test-Path $Out) { Remove-Item $Out -Recurse -Force }
New-Item -ItemType Directory -Path $Out | Out-Null

$sources = @()
$sources += Get-ChildItem (Join-Path $Root 'src') -Recurse -Filter *.java | ForEach-Object { $_.FullName }
$sources += Get-ChildItem (Join-Path $Root 'tests') -Filter *.java | ForEach-Object { $_.FullName }

$argsList = @('-J-Duser.language=en', '-J-Duser.country=US', '-encoding', 'UTF-8', '--release', '25',
    '-nowarn', '-cp', $Classpath, '-d', $Out) + $sources
& $Javac @argsList
if ($LASTEXITCODE -ne 0) { throw "javac failed with exit code $LASTEXITCODE" }

$nmsJar = Join-Path $Root 'lib\server\purpur-26.3-nms.jar'
& $Java -cp "$Out;$Classpath" com.netslim.tests.NetSlimTests $nmsJar
if ($LASTEXITCODE -ne 0) { throw "tests failed with exit code $LASTEXITCODE" }
