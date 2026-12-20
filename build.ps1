param(
    [string]$PackageId = "io.github.qianjioffline.module",
    [int]$VersionCode = 100,
    [string]$VersionName = "1.0.0",
    [string]$KeystorePath = "",
    [string]$KeyAlias = "qianjioffline",
    [string]$StorePass = "android",
    [string]$KeyPass = "android",
    [string]$OutApk = ""
)

$ErrorActionPreference = "Stop"

$Root = $PSScriptRoot
$Build = "$Root\build"
$AndroidJar = "D:\Dev\Android\platforms\android-36\android.jar"
$BT = "D:\Dev\Android\build-tools\37.0.0"
$JavaBin = "D:\Dev\JDK21\bin"

if (Test-Path $Build) { Remove-Item -Recurse -Force $Build }
New-Item -ItemType Directory -Force "$Build\res_flat", "$Build\stub_cls", "$Build\app_cls", "$Build\dex" | Out-Null

# Prepare manifest with requested PackageId / VersionCode / VersionName
$ManifestText = Get-Content "$Root\AndroidManifest.xml" -Raw -Encoding UTF8
$ManifestText = $ManifestText -replace 'package="[^"]+"', "package=`"$PackageId`""
$ManifestText = $ManifestText -replace 'android:versionCode="[^"]+"', "android:versionCode=`"$VersionCode`""
$ManifestText = $ManifestText -replace 'android:versionName="[^"]+"', "android:versionName=`"$VersionName`""
$BuildManifest = "$Build\AndroidManifest.xml"
[System.IO.File]::WriteAllText($BuildManifest, $ManifestText, (New-Object System.Text.UTF8Encoding($false)))

# 1. Compile resources with aapt2
& "$BT\aapt2.exe" compile --dir "$Root\res" -o "$Build\res.zip"
& "$BT\aapt2.exe" link -I $AndroidJar --manifest $BuildManifest -A "$Root\assets" -o "$Build\unsigned.apk" "$Build\res.zip"

# 2. Compile compile-only Xposed & AndroidAppHelper stubs
$StubFiles = Get-ChildItem -Recurse "$Root\stubs" -Filter *.java | ForEach-Object { $_.FullName }
& "$JavaBin\javac.exe" --release 11 -cp $AndroidJar -d "$Build\stub_cls" $StubFiles

# 3. Compile module source against android.jar + stubs
$SrcFiles = Get-ChildItem -Recurse "$Root\src" -Filter *.java | ForEach-Object { $_.FullName }
& "$JavaBin\javac.exe" --release 11 -cp "$AndroidJar;$Build\stub_cls" -d "$Build\app_cls" $SrcFiles

# 4. Dex ONLY app_cls (never package compile-only stubs!)
$ClsFiles = Get-ChildItem -Recurse "$Build\app_cls" -Filter *.class | ForEach-Object { $_.FullName }
& "$BT\d8.bat" --min-api 26 --output "$Build\dex" $ClsFiles

# 5. Add classes.dex into unsigned.apk
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$Build\unsigned.apk", 'Update')
[System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$Build\dex\classes.dex", "classes.dex") | Out-Null
$zip.Dispose()

# 6. Zipalign
& "$BT\zipalign.exe" -f 4 "$Build\unsigned.apk" "$Build\aligned.apk"

# 7. Sign APK
if ([string]::IsNullOrWhiteSpace($KeystorePath)) {
    $KeystorePath = "$Build\dev-test.jks"
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    & "$JavaBin\keytool.exe" -genkeypair -keystore $KeystorePath -storepass $StorePass -alias $KeyAlias -keypass $KeyPass -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=QianjiOffline,O=OpenSource" 2>&1 | Out-Null
    $ErrorActionPreference = $prevEap
    if ($LASTEXITCODE -ne 0) { throw "keytool failed with exit code $LASTEXITCODE" }
}
if ([string]::IsNullOrWhiteSpace($OutApk)) {
    $OutApk = "$Root\..\lsposed_repo\qianji-offline-v$VersionName-$VersionCode.apk"
}
& "$BT\apksigner.bat" sign --ks $KeystorePath --ks-pass "pass:$StorePass" --key-pass "pass:$KeyPass" --out $OutApk "$Build\aligned.apk"
& "$BT\apksigner.bat" verify --verbose $OutApk | Select-Object -First 6
Write-Host "Built successfully: $OutApk (package=$PackageId, version=$VersionName/$VersionCode)"
