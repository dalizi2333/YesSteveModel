# Windows x64, JDK 25. Uses the dependencies cached by the Minecraft 26.1.2 dev environment.
param(
    [string] $JavaHome,
    [string] $FlywheelRoot,
    [ValidateSet('33', '41', '43')] [string] $Context = '33',
    [ValidateSet('ubo', 'ssbo')] [string] $Palette = 'ssbo',
    [string] $Avatar
)
$ErrorActionPreference = 'Stop'
$java = if ($JavaHome) { Join-Path $JavaHome 'bin/java.exe' } else { (Get-Command java.exe).Source }
$javac = Join-Path (Split-Path $java) 'javac.exe'
$root = (Resolve-Path "$PSScriptRoot/../../../..").Path
$out = Join-Path $root 'build/verification/gpu-probe'
$src = Join-Path $root 'src/main/java/com/elfmcys/ysm/client/render/gpu'

if (!$FlywheelRoot) { $FlywheelRoot = Join-Path $root '../../Flywheel-gpu-item-vertices' }
$build = (Resolve-Path "$FlywheelRoot/neoforge/build").Path
$flywheel = (Resolve-Path "$build/libs/flywheel-neoforge-1.0.7-mc26.1.jar").Path
$mc = (Resolve-Path "$build/moddev/artifacts/minecraft-patched-26.1.2.126.jar").Path
$manifest = "$build/tmp/createMinecraftArtifacts/nfrt_artifact_manifest.properties"
# Resolve only the runtime dependencies used by RenderSystem, GlBuffer and this probe.
$runtime = 'net.neoforged:bus', 'net.neoforged.fancymodloader:loader', 'net.neoforged:neoforge:26.1.2.126:universal',
    'net.neoforged:mergetool:2.0.7:api',
    'org.lwjgl:lwjgl:3.4.1', 'org.lwjgl:lwjgl-glfw:3.4.1', 'org.lwjgl:lwjgl-opengl:3.4.1', 'org.joml:joml:1.10.8',
    'com.mojang:brigadier', 'com.mojang:logging', 'com.mojang:jtracy', 'org.slf4j:slf4j-api', 'org.apache.logging.log4j:log4j-api',
    'org.apache.logging.log4j:log4j-core', 'org.apache.logging.log4j:log4j-slf4j2-impl',
    'com.google.guava:guava', 'com.google.guava:failureaccess', 'org.apache.commons:commons-lang3',
    'it.unimi.dsi:fastutil:8.5.18', 'com.google.code.gson:gson:2.13.2'
$jars = @(
    $flywheel
    $mc
    foreach ($line in Get-Content -LiteralPath $manifest) {
        if ($line.StartsWith('#')) { continue }
        $coordinate, $path = $line.Replace('\:', ':').Replace('\\', '\') -split '=', 2
        if (!$path) { continue }
        $id = $coordinate -replace ':natives-windows$', ''
        if ($runtime -contains $id -or $runtime -contains ($id -replace '^([^:]+:[^:]+):[^:]+$', '$1')) { $path }
    }
)
$sources = @(
    "$PSScriptRoot/RenderProbe.java"
    "$PSScriptRoot/PhysicsProbe.java"
    foreach ($name in 'DrawInputs', 'StaticMesh', 'BoneProgram', 'BonePipeline', 'AvatarProduct') {
        Join-Path $src "$name.java"
    }
)
$null = New-Item -ItemType Directory -Path $out -Force
& $javac --release 25 -encoding UTF-8 -proc:none -d $out -cp ($jars -join ';') -sourcepath "$root/src/main/java;$root/../model/src/main/java" @sources
if ($LASTEXITCODE) { throw 'RenderProbe compilation failed' }
$classpath = @($out, "$root/src/main/resources") + $jars
$assetArgs = @()
if ($Avatar) { $assetArgs += (Resolve-Path -LiteralPath $Avatar).Path }
Push-Location -LiteralPath $out
try {
    & $java --enable-native-access=ALL-UNNAMED "-Dprobe.context=$Context" "-Dysm.gpu.palette=$Palette" -cp ($classpath -join ';') com.elfmcys.ysm.client.render.gpu.RenderProbe @assetArgs
    if ($LASTEXITCODE) { throw "RenderProbe failed ($LASTEXITCODE)" }
} finally {
    Pop-Location
}
