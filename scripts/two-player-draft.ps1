# Hosts a two-player draft from a cube with no agent and no Forge window: MatchHost with --variant.
#   .\scripts\two-player-draft.ps1 -Variant glimpse -Cube "Best of Innistrad"
# Each player joins from a Forge client (Online Multiplayer, Join) at one of the addresses printed, readies,
# drafts, builds a deck and readies again. From rochester on, the drafts in the list below are made in a web browser,
# at the address the host sends each player in the lobby's chat. Its port is the one after -Port, and Windows may
# ask to let Java through the firewall. With -Ai the second seat is Forge's AI. Ctrl+C stops the host.
param(
    [Parameter(Mandatory)][ValidateSet("glimpse", "1-2-1", "pancake", "rochester", "double-rochester", "grid", "winston", "winchester", "solomon", "backdraft", "glide", "twisted", "shared-sealed")][string]$Variant,
    # The Name of a .draft file in Forge's res\draft
    [Parameter(Mandatory)][string]$Cube,
    [string]$ForgeHome = $env:FORGE_HOME,
    [string]$BridgeJar = $env:FORGE_BRIDGE_JAR,
    [int]$Port = 36743,
    [ValidateSet(1, 3, 5)][int]$Games = 1,
    # Forge's AI takes the second seat. Not for the drafts made in a browser.
    [switch]$Ai
)

if (-not $ForgeHome) { throw "Set -ForgeHome or FORGE_HOME to the folder Forge is installed in." }
$forgeJar = @(Get-ChildItem -Path $ForgeHome -Filter "forge-gui-desktop-*-jar-with-dependencies.jar")
if ($forgeJar.Count -eq 0) { throw "No forge-gui-desktop-<version>-jar-with-dependencies.jar in $ForgeHome." }
if ($forgeJar.Count -gt 1) { throw "More than one Forge jar in ${ForgeHome}: $($forgeJar.Name -join ', '). Leave the one the bridge jar is built for." }
$forgeJar = $forgeJar[0]
# 2.0.17 for both a 2.0.17 snapshot and the release.
$forgeApi = $forgeJar.Name -replace '^forge-gui-desktop-([0-9.]+[0-9]).*$', '$1'
if (-not $BridgeJar) {
    $built = @(Get-ChildItem -Path (Join-Path $PSScriptRoot "..\target") -Filter "forge-agent-bridge-*.jar" -ErrorAction SilentlyContinue)
    if ($built.Count -eq 0) { throw "Set -BridgeJar or FORGE_BRIDGE_JAR to a forge-agent-bridge jar, or build one in the bridge's folder with: mvn -B package `"-Dforge.api=$forgeApi`" `"-Dforge.jar=$($forgeJar.FullName)`"" }
    if ($built.Count -gt 1) { throw "More than one bridge jar in target: $($built.Name -join ', '). Name one with -BridgeJar." }
    $BridgeJar = $built[0].FullName
}
# A relative path is the caller's, and the host starts in Forge's folder.
if (-not (Test-Path -LiteralPath $BridgeJar -PathType Leaf)) { throw "No bridge jar at $BridgeJar." }
$BridgeJar = (Resolve-Path -LiteralPath $BridgeJar).Path

$addresses = Get-NetIPAddress -AddressFamily IPv4 | Where-Object { $_.IPAddress -notlike "127.*" -and $_.IPAddress -notlike "169.254.*" } | ForEach-Object { $_.IPAddress }
Write-Host "Players join at port $Port on: $($addresses -join ', ')"

$hostArgs = @("--port", $Port, "--seats", 2, "--games", $Games, "--draft", "--cube", $Cube, "--variant", $Variant)
if ($Ai) { $hostArgs += @("--ai", 1) }
# Forge reads res from the working directory.
Push-Location $ForgeHome
try {
    & java "-Djava.awt.headless=true" "-Dfile.encoding=UTF-8" "-Dio.netty.tryReflectionSetAccessible=true" "-Xmx2048m" -cp "$BridgeJar;$($forgeJar.FullName)" forge.agent.MatchHost @hostArgs
} finally {
    Pop-Location
}
exit $LASTEXITCODE
