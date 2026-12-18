# Launches the forge-llm tools on Windows (PowerShell). Usually started through llm.cmd.
#
#   llm play  [options]   play a real game in the Forge window against LLM opponents
#   llm run   [options]   headless games (statistics, transcripts)
#   llm forge             Forge itself, with an LLM seat in the lobby (settings: llm.properties)
#   llm compare [options] the same games under several agent setups (billed with the tiered agent)
#
# Build first (from the repository root):  mvn -pl forge-llm -am compile
# Needs a Java 17+ runtime: JAVA_HOME is used when set, otherwise "java" from the PATH.
# Options are described in forge-llm/README.md and in the javadoc of forge.llm.run.RunOptions.
#
# (PowerShell rather than plain cmd because the classpath is ~10,000 characters, longer than cmd can handle.)
param(
    [Parameter(Position = 0)][string]$Mode,
    [Parameter(ValueFromRemainingArguments = $true)][string[]]$Rest
)
$ErrorActionPreference = 'Stop'
Set-Location (Join-Path $PSScriptRoot '..')

$main = switch ($Mode) {
    'play'  { 'forge.llm.run.PlayVsLlm' }
    'run'   { 'forge.llm.run.LlmMatchRunner' }
    'forge' { 'forge.view.Main' }
    'compare' { 'forge.llm.run.LlmCompare' }
    default { Write-Host 'Usage: llm <play|run|forge|compare> [options]'; exit 2 }
}

if (-not (Test-Path 'target/classpath.txt')) {
    Write-Host 'target/classpath.txt not found. Build first, from the repository root:'
    Write-Host '    mvn -pl forge-llm -am compile'
    exit 1
}
$classpath = 'target/classes;' + (Get-Content 'target/classpath.txt' -Raw).Trim()
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { 'java' }

$jvm = @('-Xmx3g', '-Dfile.encoding=UTF-8', '-Dio.netty.tryReflectionSetAccessible=true')
foreach ($open in @(
        'java.desktop/java.beans', 'java.desktop/javax.swing.border', 'java.desktop/javax.swing.event', 'java.desktop/sun.swing',
        'java.desktop/java.awt.image', 'java.desktop/java.awt.color', 'java.desktop/sun.awt.image', 'java.desktop/javax.swing',
        'java.desktop/java.awt', 'java.desktop/java.awt.font', 'java.base/java.util', 'java.base/java.lang',
        'java.base/java.lang.reflect', 'java.base/java.text', 'java.base/jdk.internal.misc', 'java.base/sun.nio.ch',
        'java.base/java.nio', 'java.base/java.math', 'java.base/java.util.concurrent', 'java.base/java.net')) {
    $jvm += '--add-opens'
    $jvm += "$open=ALL-UNNAMED"
}

& $java @jvm -cp $classpath $main @Rest
exit $LASTEXITCODE
