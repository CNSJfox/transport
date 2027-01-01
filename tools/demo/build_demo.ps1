# 离线演示渲染器的编译与运行脚本（使用本机 Fabric Loom 缓存里的 Minecraft jar 与依赖）
# 用法：powershell -NoProfile -ExecutionPolicy Bypass -File tools\demo\build_demo.ps1
$ErrorActionPreference = 'Stop'
$root = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
Set-Location $root

$jdk = 'C:\Program Files\Java\jdk-25.0.5.0.3\bin'
if (-not (Test-Path (Join-Path $jdk 'javac.exe'))) {
    $jdk = Split-Path (Get-Command javac).Source
}
$mc = Join-Path $env:USERPROFILE '.gradle\caches\fabric-loom\26.1.2\minecraft-merged.jar'
$gson = Get-ChildItem (Join-Path $env:USERPROFILE '.gradle\caches\modules-2\files-2.1\com.google.code.gson\gson\2.13.2') -Recurse -Filter 'gson-2.13.2.jar' | Select-Object -First 1 -ExpandProperty FullName
$guava = Get-ChildItem (Join-Path $env:USERPROFILE '.gradle\caches\modules-2\files-2.1\com.google.guava\guava') -Recurse -Filter 'guava-*.jar' | Where-Object { $_.Name -notmatch 'sources|javadoc' } | Select-Object -First 1 -ExpandProperty FullName
$failure = Get-ChildItem (Join-Path $env:USERPROFILE '.gradle\caches\modules-2\files-2.1\com.google.guava\failureaccess') -Recurse -Filter '*.jar' | Where-Object { $_.Name -notmatch 'sources|javadoc' } | Select-Object -First 1 -ExpandProperty FullName
$fastutil = Get-ChildItem (Join-Path $env:USERPROFILE '.gradle\caches\modules-2\files-2.1\it.unimi.dsi\fastutil') -Recurse -Filter 'fastutil-*.jar' | Where-Object { $_.Name -notmatch 'sources|javadoc' } | Select-Object -First 1 -ExpandProperty FullName
$logging = Get-ChildItem (Join-Path $env:USERPROFILE '.gradle\caches\modules-2\files-2.1\com.mojang\logging') -Recurse -Filter 'logging-*.jar' | Where-Object { $_.Name -notmatch 'sources|javadoc' } | Sort-Object FullName | Select-Object -Last 1 -ExpandProperty FullName
$log4jApi = Get-ChildItem (Join-Path $env:USERPROFILE '.gradle\caches\modules-2\files-2.1\org.apache.logging.log4j\log4j-api') -Recurse -Filter 'log4j-api-*.jar' | Where-Object { $_.Name -notmatch 'sources|javadoc' } | Sort-Object FullName | Select-Object -Last 1 -ExpandProperty FullName
$slf4j = Get-ChildItem (Join-Path $env:USERPROFILE '.gradle\caches\modules-2\files-2.1\org.slf4j\slf4j-api') -Recurse -Filter 'slf4j-api-*.jar' | Where-Object { $_.Name -notmatch 'sources|javadoc' } | Sort-Object FullName | Select-Object -Last 1 -ExpandProperty FullName
$joml = Get-ChildItem (Join-Path $env:USERPROFILE '.gradle\caches\modules-2\files-2.1\org.joml\joml') -Recurse -Filter 'joml-*.jar' | Where-Object { $_.Name -notmatch 'sources|javadoc' } | Sort-Object FullName | Select-Object -Last 1 -ExpandProperty FullName
$cp = @($mc, $gson, $guava, $failure, $fastutil, $logging, $log4jApi, $slf4j, $joml) -join ';'

$out = Join-Path $root 'tools\demo\out'
New-Item -ItemType Directory -Force $out | Out-Null
& (Join-Path $jdk 'javac.exe') -encoding UTF-8 -cp $cp -d $out `
    'src\main\java\dev\transport\route\RailSchematic.java' `
    'src\main\java\dev\transport\route\RailMapArt.java' `
    'tools\demo\McFont.java' 'tools\demo\DemoRender.java'
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& (Join-Path $jdk 'java.exe') '-Dfile.encoding=UTF-8' -cp "$out;$cp" DemoRender
exit $LASTEXITCODE
