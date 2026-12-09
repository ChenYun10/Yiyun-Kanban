$ErrorActionPreference = 'Stop'
$JDK = 'C:\dev\toolchain\jdk-17.0.21+9'
$SDK = 'C:\dev\toolchain\sdk'
$BT  = "$SDK\build-tools\33.0.2"
$PLAT = "$SDK\platforms\android-33\android.jar"
$proj = $PSScriptRoot
$out = Join-Path $proj 'build'

$env:JAVA_HOME = $JDK
$env:Path = "$JDK\bin;$env:Path"

Remove-Item $out -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force "$out\obj" | Out-Null

Write-Host '== javac =='
$srcs = Get-ChildItem "$proj\src" -Recurse -Filter *.java | ForEach-Object { $_.FullName }
& "$JDK\bin\javac.exe" -source 11 -target 11 -encoding UTF-8 -classpath $PLAT -d "$out\obj" $srcs
if ($LASTEXITCODE -ne 0) { throw 'javac failed' }

Write-Host '== d8 =='
$classFiles = Get-ChildItem "$out\obj" -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& "$JDK\bin\java.exe" -cp "$BT\lib\d8.jar" com.android.tools.r8.D8 --lib $PLAT --min-api 26 --output $out @classFiles
if ($LASTEXITCODE -ne 0) { throw 'd8 failed' }

Write-Host '== aapt2 link =='
& "$BT\aapt2.exe" link -o "$out\base.apk" -I $PLAT --manifest "$proj\AndroidManifest.xml" -A "$proj\assets" --min-sdk-version 26 --target-sdk-version 33 --version-code 1 --version-name 1.0
if ($LASTEXITCODE -ne 0) { throw 'aapt2 link failed' }

Write-Host '== add classes.dex =='
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$out\base.apk", [System.IO.Compression.ZipArchiveMode]::Update)
[System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$out\classes.dex", 'classes.dex') | Out-Null
$zip.Dispose()

Write-Host '== zipalign =='
& "$BT\zipalign.exe" -f 4 "$out\base.apk" "$out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw 'zipalign failed' }

Write-Host '== sign =='
if (-not (Test-Path "$proj\debug.keystore")) {
    & "$JDK\bin\keytool.exe" -genkeypair -keystore "$proj\debug.keystore" -alias dash -keyalg RSA -keysize 2048 -validity 10000 -storepass android -keypass android -dname 'CN=Dash,OU=Dev,O=Home,L=CN,ST=CN,C=CN'
    if ($LASTEXITCODE -ne 0) { throw 'keytool failed' }
}
& "$BT\apksigner.bat" sign --ks "$proj\debug.keystore" --ks-pass pass:android --key-pass pass:android --out "$out\dash.apk" "$out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw 'sign failed' }

Write-Host "APK => $out\dash.apk"
