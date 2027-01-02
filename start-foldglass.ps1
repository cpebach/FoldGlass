# FoldGlass の補助プロセスをスマホ上で起動する（スマホの再起動後に必要）
# アプリが未インストールなら dist\FoldGlass.apk を入れ、「他のアプリの上に重ねて表示」を許可する
param([string]$Adb = 'C:\ADB\adb.exe', [string]$Serial)
$t = if ($Serial) { @('-s', $Serial) } else { @() }
$apk = Join-Path $PSScriptRoot 'dist\FoldGlass.apk'
if (-not (& $Adb @t shell pm path com.foldglass)) {
    if (-not (Test-Path $apk)) { throw 'dist\FoldGlass.apk がありません。リリースからダウンロードして置くか、.\gradlew.bat assembleDebug でビルドしてください' }
    & $Adb @t install -r $apk
    if ($LASTEXITCODE) { throw 'インストールに失敗しました' }
}
& $Adb @t shell appops set com.foldglass SYSTEM_ALERT_WINDOW allow
& $Adb @t shell 'pkill -f [c]om.foldglass.Server && echo stopped for a restart >>/data/local/tmp/foldglass.log; mv -f /data/local/tmp/foldglass.log /data/local/tmp/foldglass.log.1 2>/dev/null'
& $Adb @t shell 'CLASSPATH=$(pm path com.foldglass | head -1 | cut -d: -f2) setsid nohup app_process /system/bin com.foldglass.Server >/data/local/tmp/foldglass.log 2>&1 </dev/null &'
Start-Sleep 3
& $Adb @t shell cat /data/local/tmp/foldglass.log
