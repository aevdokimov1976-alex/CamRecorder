param(
    [string] $SdkRoot = $env:ANDROID_HOME,
    [string] $JdkRoot = $env:JAVA_HOME,
    [string] $NdkRoot = $env:ANDROID_NDK_HOME,
    [string] $ClientDir = (Join-Path $PSScriptRoot 'vendor\arm64-v8a'),
    [string] $SigningKey,
    [switch] $Camera2Only,
    [switch] $ReuseH9,
    [switch] $AccessProbe
)

# The ARM64 build also uses the NDK and the matching H9 client libraries.
$ErrorActionPreference = 'Stop'
if (-not $SdkRoot) { $SdkRoot = $env:ANDROID_SDK_ROOT }
if (-not $SdkRoot) { $SdkRoot = Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
$buildTools = Join-Path $SdkRoot 'build-tools\33.0.1'
$platform = Join-Path $SdkRoot 'platforms\android-33\android.jar'
if (-not (Test-Path $platform) -or -not (Test-Path "$buildTools\lib\d8.jar")) {
    throw 'Install SDK Platform 33 and Build Tools 33.0.1 or provide -SdkRoot.'
}

function Invoke-Checked([string] $Executable, [string[]] $Arguments) {
    & $Executable @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Executable exited with code $LASTEXITCODE" }
}
function Get-JdkTool([string] $Name) {
    if ($JdkRoot) { return (Get-Item -LiteralPath "$JdkRoot\bin\$Name.exe").FullName }
    return (Get-Command "$Name.exe" -CommandType Application | Select-Object -First 1).Source
}

$java = Get-JdkTool 'java'
$javac = Get-JdkTool 'javac'
$jar = Get-JdkTool 'jar'
$keytool = Get-JdkTool 'keytool'
$aapt = Join-Path $buildTools 'aapt2.exe'
$signer = Join-Path $buildTools 'lib\apksigner.jar'
$buildId = [guid]::NewGuid().ToString('N')
$stage = "build\$buildId"

Push-Location -LiteralPath $PSScriptRoot
try {
    foreach ($directory in @("$stage\classes", "$stage\dex", "$stage\generated", '.signing', 'dist')) {
        New-Item -ItemType Directory -Force -Path $directory | Out-Null
    }
    $manifest = if ($AccessProbe) { 'app\src\access\AndroidManifest.xml' } else { 'app\src\main\AndroidManifest.xml' }
    [xml] $appManifest = Get-Content -LiteralPath $manifest -Raw -Encoding UTF8
    $minApi = $appManifest.manifest.'uses-sdk'.GetAttribute('minSdkVersion', 'http://schemas.android.com/apk/res/android')
    if ($minApi -notmatch '^\d+$') { throw 'The manifest must declare a numeric android:minSdkVersion.' }
    $linkArgs = @('link', '-I', $platform, '--manifest', $manifest, '--java', "$stage\generated", '-o', "$stage\base.apk")
    if (Test-Path 'app\src\main\res') {
        Invoke-Checked $aapt @('compile', '--dir', 'app\src\main\res', '-o', "$stage\resources.zip")
        $linkArgs += "$stage\resources.zip"
    }
    if (Test-Path 'app\src\main\assets') { $linkArgs += @('-A', 'app\src\main\assets') }
    if ($Camera2Only) {
        New-Item -ItemType Directory -Path "$stage/variant" | Out-Null
        Set-Content "$stage/variant/camera2.txt" -Value Camera2 -Encoding ascii
        $linkArgs += @('-A', "$stage/variant")
    }
    Invoke-Checked $aapt $linkArgs

    $sources = Get-ChildItem -LiteralPath 'app\src\main\java', "$stage\generated" -Filter '*.java' -File -Recurse
    if ($AccessProbe) { $sources += Get-ChildItem -LiteralPath 'app\src\access\java' -Filter '*.java' -File -Recurse }
    $compileArgs = @('-encoding', 'UTF-8', '--release', '8', '-classpath', $platform, '-d', "$stage\classes")
    Invoke-Checked $javac ($compileArgs + $sources.FullName)
    Invoke-Checked $jar @('cf', "$stage\classes.jar", '-C', "$stage\classes", '.')
    Invoke-Checked $java @('-classpath', "$buildTools\lib\d8.jar", 'com.android.tools.r8.D8', '--release', '--min-api', $minApi, '--lib', $platform, '--output', "$stage\dex", "$stage\classes.jar")
    $dexFiles = @(Get-ChildItem -LiteralPath "$stage\dex" -Filter 'classes*.dex' -File)
    if ($dexFiles.Count -eq 0) { throw 'D8 produced no DEX files.' }
    $addDexArgs = @('uf', "$stage\base.apk")
    foreach ($file in $dexFiles) { $addDexArgs += @('-C', "$stage\dex", $file.Name) }
    Invoke-Checked $jar $addDexArgs
    if (-not $Camera2Only) {
        $native = "$stage\lib\arm64-v8a"
        New-Item -ItemType Directory -Force -Path $native | Out-Null
        if ($ReuseH9) {
            # The 0.26 camera bridge is reusable only for the identical native source.
            if ((Get-FileHash 'app\src\main\cpp\h9.c').Hash -ne 'C5E0AA155CAD043858F5CF6596233303B1A9B6ABAA143F000F62B46F56B1860B') {
                throw 'Native source changed. Build with NDK.'
            }
            $original = 'dist\0.26\CamRecorder-0.26.apk'
            if ((Get-FileHash $original).Hash -ne '81B0334EFDBA7819017460301A4E0EE3B9E51D9698F60DCB87891C4391340C4C') {
                throw 'The verified 0.26 APK is required for -ReuseH9.'
            }
            Add-Type -AssemblyName System.IO.Compression.FileSystem
            $apk = [IO.Compression.ZipFile]::OpenRead((Resolve-Path $original).Path)
            try {
                [IO.Compression.ZipFileExtensions]::ExtractToFile($apk.GetEntry('lib/arm64-v8a/libh9.so'), (Join-Path $PSScriptRoot "$native\libh9.so"))
            } finally { $apk.Dispose() }
        } else {
            if (-not $NdkRoot) {
                $NdkRoot = Join-Path $SdkRoot 'ndk\27.3.13750724'
                if (-not (Test-Path -LiteralPath $NdkRoot)) {
                    $NdkRoot = Join-Path $env:TEMP 'camrecorder-build-tools\android-ndk-r27d'
                }
            }
            $clang = Join-Path $NdkRoot 'toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe'
            if (-not (Test-Path -LiteralPath $clang)) { throw 'Install NDK r27d or set -NdkRoot.' }
            Invoke-Checked $clang @('-target','aarch64-linux-android28','-shared','-O2','-fPIC','-std=c11',
                '-Wall','-Werror','-Wl,--no-undefined','-Wl,-z,max-page-size=16384','-o',"$native\libh9.so",
                'app\src\main\cpp\h9.c','-landroid','-lGLESv2','-ldl','-llog')
        }
        foreach ($name in @('libais_client.so','libuhab.so','libmmosal_proprietary.so','libc++.so','libcutils.so','libutils.so','libvndksupport.so')) {
            Copy-Item -LiteralPath (Join-Path $ClientDir $name) -Destination $native
        }
        Invoke-Checked $jar @('uf',"$stage\base.apk",'-C',$stage,'lib')
    }
    Invoke-Checked "$buildTools\zipalign.exe" @('-f', '4', "$stage\base.apk", "$stage\aligned.apk")

    # This local development key is reused so builds can update the app in place.
    $key = if ($SigningKey) { (Resolve-Path -LiteralPath $SigningKey).Path } else { '.signing\recorder-dev.p12' }
    if (-not (Test-Path $key)) {
        Invoke-Checked $keytool @('-genkeypair', '-storetype', 'PKCS12', '-keystore', "$stage\new-key.p12", '-storepass', 'android', '-keypass', 'android', '-alias', 'recorder', '-dname', 'CN=Standalone Recorder Development', '-keyalg', 'RSA', '-keysize', '3072', '-validity', '10000')
        Move-Item -LiteralPath "$stage\new-key.p12" -Destination $key
    }
    Invoke-Checked $java @('-jar', $signer, 'sign', '--ks', $key, '--ks-key-alias', 'recorder', '--ks-pass', 'pass:android', '--v4-signing-enabled', 'false', '--out', "$stage\signed.apk", "$stage\aligned.apk")
    Invoke-Checked $java @('-jar', $signer, 'verify', '--verbose', '--print-certs', "$stage\signed.apk")
    Invoke-Checked "$buildTools\zipalign.exe" @('-c', '4', "$stage\signed.apk")
    $version = $appManifest.manifest.GetAttribute('versionName','http://schemas.android.com/apk/res/android')
    $release = "dist\$version"
    $baseName = "CamRecorder-$version"
    New-Item -ItemType Directory -Force -Path $release | Out-Null
    $destination = if ($Camera2Only) { "build\$baseName-Camera2.apk" } else { "$release\$baseName.apk" }
    Copy-Item -LiteralPath "$stage\signed.apk" -Destination $destination -Force
    Write-Output (Get-Item -LiteralPath $destination).FullName
    if (-not $Camera2Only) {
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $bundle = "$stage\usb"
        New-Item -ItemType Directory -Path $bundle -Force | Out-Null
        $packageName = $appManifest.manifest.package
        if ($AccessProbe) {
            $diagnostics = "$bundle\Android\data\$packageName\files\Movies\CamRecorder\Diagnostics"
            New-Item -ItemType Directory -Path $diagnostics -Force | Out-Null
            $note = "Haval H9 · Дорожная запись`r`nДля экспорта отчёта откройте Диагностику и нажмите «TXT на USB»."
            [IO.File]::WriteAllText((Join-Path $PSScriptRoot "$diagnostics\README.txt"),$note,[Text.UTF8Encoding]::new($true))
        } else {
            $appFiles = "$bundle\Android\data\$packageName\files"
            New-Item -ItemType Directory -Path $appFiles -Force | Out-Null
            $note = 'CamRecorder создаёт здесь папку Records после подключения флешки.'
            [IO.File]::WriteAllText((Join-Path $PSScriptRoot "$appFiles\README.txt"),$note,[Text.UTF8Encoding]::new($true))
        }
        Copy-Item -LiteralPath $destination -Destination "$bundle\$baseName.apk"
        [IO.Compression.ZipFile]::CreateFromDirectory((Join-Path $PSScriptRoot $bundle),(Join-Path $PSScriptRoot "$stage\usb.zip"))
        Copy-Item -LiteralPath "$stage\usb.zip" -Destination "$release\$baseName-USB.zip" -Force
        Write-Output (Get-Item -LiteralPath "$release\$baseName-USB.zip").FullName
    }
} finally {
    $expected = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot $stage))
    if ((Test-Path -LiteralPath $stage) -and (Resolve-Path -LiteralPath $stage).Path -eq $expected) {
        Remove-Item -LiteralPath $expected -Recurse -Force
    }
    Pop-Location
}
