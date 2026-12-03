$ErrorActionPreference = "Stop"

# 工具链发现脚本。
# 优先使用已存在的环境变量；没有的话尝试自动探测。
# 想覆盖请先设置：
#   $env:JAVA_HOME / $env:ANDROID_HOME / $env:GRADLE_USER_HOME
# 用法： . .\tools\env.ps1   （注意前面有一个点和空格，表示在当前会话生效）

if (-not $env:JAVA_HOME) {
    $jdk = Get-ChildItem "C:\Program Files\Eclipse Adoptium\jdk-*" -Directory -ErrorAction SilentlyContinue |
           Sort-Object Name -Descending | Select-Object -First 1
    if ($jdk) { $env:JAVA_HOME = $jdk.FullName }
}
if (-not $env:JAVA_HOME) {
    $jdk = Get-ChildItem "C:\Program Files\Java\jdk-*" -Directory -ErrorAction SilentlyContinue |
           Sort-Object Name -Descending | Select-Object -First 1
    if ($jdk) { $env:JAVA_HOME = $jdk.FullName }
}
if (-not $env:JAVA_HOME) {
    throw "JAVA_HOME 未设置，也没自动找到 JDK。请设置 `$env:JAVA_HOME 指向 JDK 17 或更高版本。"
}

if (-not $env:ANDROID_HOME) {
    $candidates = @(
        (Join-Path $env:LOCALAPPDATA "Android\Sdk"),
        "C:\Android\Sdk"
    )
    foreach ($p in $candidates) {
        if (Test-Path $p) { $env:ANDROID_HOME = $p; break }
    }
}
if (-not $env:ANDROID_HOME) {
    throw "ANDROID_HOME 未设置，也没自动找到 Android SDK。请设置 `$env:ANDROID_HOME。"
}
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME

# 默认用用户目录下的全局 Gradle 缓存。
# 以前这里指向项目内的 .gradle-home，会让缓存涨到几个 GB 并污染仓库，已改正。
if (-not $env:GRADLE_USER_HOME) {
    $env:GRADLE_USER_HOME = Join-Path $env:USERPROFILE ".gradle"
}

$env:PATH = "$env:JAVA_HOME\bin;$env:ANDROID_HOME\platform-tools;" + $env:PATH

Write-Output "JAVA_HOME        = $env:JAVA_HOME"
Write-Output "ANDROID_HOME     = $env:ANDROID_HOME"
Write-Output "GRADLE_USER_HOME = $env:GRADLE_USER_HOME"
