param(
    [string]$OutputDirectory = "artifacts/release-gate",
    [switch]$SkipBuild,
    [string]$MavenCommand,
    [string]$JavaCommand
)

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
Set-Location $root
# On Windows some JDK 17 builds derive Unix-domain socket paths from long Maven temp dirs.
# Keep the existing repository-local test socket directory short for Maven and Surefire forks.
$socketDirectory = Join-Path $root '.tmp/nio'
New-Item -ItemType Directory -Force -Path $socketDirectory | Out-Null
$stamp = (Get-Date -Format 'yyyyMMdd-HHmmss') + '-' + [guid]::NewGuid().ToString('N').Substring(0, 6)
$output = Join-Path $OutputDirectory $stamp
New-Item -ItemType Directory -Force -Path $output | Out-Null
$summary = [System.Collections.Generic.List[object]]::new()

function Resolve-Tool([string]$Name, [string[]]$Candidates) {
    if ($Name) {
        $explicit = Get-Command $Name -ErrorAction SilentlyContinue
        if ($explicit) { return $explicit.Source }
        if (Test-Path -LiteralPath $Name -PathType Leaf) { return (Resolve-Path -LiteralPath $Name).Path }
    }
    foreach ($candidate in $Candidates) {
        if ($candidate -and (Test-Path -LiteralPath $candidate -PathType Leaf)) { return $candidate }
    }
    return $null
}

function Add-Blocked([string]$Name, [string]$Reason) {
    $summary.Add([pscustomobject]@{name=$Name;status='BLOCKED';reason=$Reason;log=$null})
}

$javaCandidates = @()
if ($env:JAVA_HOME) { $javaCandidates += Join-Path $env:JAVA_HOME 'bin/java.exe' }
$java = if ($JavaCommand) { Resolve-Tool $JavaCommand @() } else { Resolve-Tool 'java' $javaCandidates }
$python = Resolve-Tool 'python' @()
$node = Resolve-Tool 'node' @()
$mavenCandidates = @()
if ($env:MAVEN_HOME) { $mavenCandidates += Join-Path $env:MAVEN_HOME 'bin/mvn.cmd' }
$wrapperCache = Join-Path $env:USERPROFILE '.m2/wrapper/dists'
if (Test-Path -LiteralPath $wrapperCache) {
    $mavenCandidates += Get-ChildItem -Path $wrapperCache -Filter mvn.cmd -Recurse -File | Select-Object -ExpandProperty FullName
}
$maven = if ($MavenCommand) { Resolve-Tool $MavenCommand @() } else { Resolve-Tool 'mvn' $mavenCandidates }
if (-not $python) { Add-Blocked 'tool-python' "Required tool 'python' was not found on PATH." }
if (-not $node) { Add-Blocked 'tool-node' "Required tool 'node' was not found on PATH." }
if (-not $SkipBuild -and -not $java -and $env:JAVA_HOME) { Add-Blocked 'tool-java' "Java was not found under JAVA_HOME '$env:JAVA_HOME'." }
if (-not $SkipBuild -and -not $maven) { Add-Blocked 'tool-maven' "Required tool 'mvn' was not found on PATH, MAVEN_HOME, or the Maven Wrapper cache." }

function Invoke-Gate([string]$Name, [string]$File, [string]$Program, [string[]]$Arguments) {
    $log = Join-Path $output $File
    $start = Get-Date
    $executionError = $null
    $previousPreference = $ErrorActionPreference
    $previousJavaToolOptions = $env:JAVA_TOOL_OPTIONS
    # Windows PowerShell 5 turns a tool's stderr (including harmless test progress) into errors.
    # Preserve it in the gate log and determine success from the actual process exit code.
    $ErrorActionPreference = 'Continue'
    if ($Name -eq 'unit-and-integration-tests') {
        $socketOption = '-Djdk.net.unixdomain.tmpdir=' + $socketDirectory
        $env:JAVA_TOOL_OPTIONS = (($previousJavaToolOptions, $socketOption | Where-Object { $_ }) -join ' ')
    }
    try {
        & $Program @Arguments *> $log
        $code = $LASTEXITCODE
    } catch {
        $executionError = $_.Exception.Message
        $code = 1
    } finally {
        $ErrorActionPreference = $previousPreference
        if ($null -eq $previousJavaToolOptions) { Remove-Item Env:JAVA_TOOL_OPTIONS -ErrorAction SilentlyContinue }
        else { $env:JAVA_TOOL_OPTIONS = $previousJavaToolOptions }
    }
    $status = if ($code -eq 0) { 'PASSED' } else { 'FAILED' }
    $summary.Add([pscustomobject]@{name=$Name;status=$status;exitCode=$code;startedAt=$start.ToString('o');durationSeconds=[math]::Round(((Get-Date)-$start).TotalSeconds,2);log=$File;error=$executionError})
    if ($status -eq 'FAILED') { Write-Warning "Gate '$Name' failed with exit code $code. See $log" }
    return $code -eq 0
}

if ($SkipBuild) {
    $summary.Add([pscustomobject]@{name='unit-and-integration-tests';status='SKIPPED';reason='-SkipBuild supplied';log=$null})
} else {
    if ($maven -and $java) {
        [void](Invoke-Gate 'unit-and-integration-tests' 'maven-verify.log' $maven @('-B','-ntp','checkstyle:check','verify','-Drover.admin.gateway-url=http://127.0.0.1:19999'))
    } else {
        Add-Blocked 'unit-and-integration-tests' 'Maven or Java executable is unavailable.'
    }
}

if ($node) {
    $jsTests = Get-ChildItem -Path (Join-Path $root 'rover-admin/src/test/js') -Filter '*.test.cjs' -File | Sort-Object Name | Select-Object -ExpandProperty FullName
    if ($jsTests) {
        [void](Invoke-Gate 'admin-ui-js-tests' 'node-admin-tests.log' $node (@('--test') + $jsTests))
    }
} else {
    Add-Blocked 'admin-ui-js-tests' 'Node executable is unavailable.'
}

if ($python) {
    if (Test-Path -LiteralPath (Join-Path $root 'ext-runners/python-runner') -PathType Container) {
        [void](Invoke-Gate 'python-ext-runner-tests' 'python-runner-tests.log' $python @('-m','unittest','discover','-s','ext-runners/python-runner','-p','test_*.py'))
    }
} else {
    Add-Blocked 'python-ext-runner-tests' 'Python executable is unavailable.'
}

$failed = @($summary | Where-Object status -in @('FAILED','BLOCKED')).Count -gt 0
$skipped = @($summary | Where-Object status -eq 'SKIPPED').Count -gt 0
$status = if ($failed) { 'FAILED' } elseif ($skipped) { 'PASSED_WITH_SKIPS' } else { 'PASSED' }
[pscustomobject]@{status=$status;createdAt=(Get-Date).ToString('o');repositoryRoot=$root;tools=@{java=$java;python=$python;node=$node;maven=$maven};gates=$summary} | ConvertTo-Json -Depth 8 | Set-Content -Encoding utf8 (Join-Path $output 'summary.json')
Write-Host "Release gate $status. Evidence: $output"
if ($failed) { exit 1 }
