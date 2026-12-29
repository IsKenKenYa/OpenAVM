# SPDX-License-Identifier: AGPL-3.0-only
# Build the same UI fixture for native and Guest runs. No device access or signing material shared with the host.
param([string]$Sdk = $env:ANDROID_HOME)
$ErrorActionPreference = 'Stop'
if (!$Sdk) { $Sdk = $env:ANDROID_SDK_ROOT }
if (!$Sdk) { $Sdk = Join-Path $env:USERPROFILE 'AppData\Local\Android\Sdk' }
$tools = Join-Path $Sdk 'build-tools\37.0.0'
$platform = Join-Path $Sdk 'platforms\android-37.2\android.jar'
if (!(Test-Path $platform)) { $platform = Join-Path $Sdk 'platforms\android-37\android.jar' }
$out = [IO.Path]::GetFullPath("$PSScriptRoot\..\..\target\v2417a-native\guest-smoke")
$package = Join-Path $out 'guest-smoke.apk'
$key = Join-Path $out 'guest-smoke.p12'
$password = Join-Path $out 'debug-password.txt'

function Invoke-SmokeTool {
    param([string]$Tool, [string[]]$Arguments)
    & $Tool @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Tool failed with status $LASTEXITCODE" }
}

New-Item -ItemType Directory -Path "$out\classes" -Force | Out-Null
Invoke-SmokeTool javac @('--release','8','-encoding','UTF-8','-classpath',$platform,
    '-d',"$out\classes","$PSScriptRoot\MainActivity.java")
Invoke-SmokeTool java @('-cp',"$tools\lib\d8.jar",'com.android.tools.r8.D8',
    '--min-api','34','--lib',$platform,'--output',$out,
    "$out\classes\org\openavm\guestsmoke\MainActivity.class")
Invoke-SmokeTool "$tools\aapt2.exe" @('link','--manifest',"$PSScriptRoot\AndroidManifest.xml",
    '-I',$platform,'-o',"$out\unsigned.apk")

# Add only the freshly built DEX. A fixed timestamp keeps repeated local builds stable.
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [IO.Compression.ZipFile]::Open("$out\unsigned.apk", [IO.Compression.ZipArchiveMode]::Update)
try {
    $dex = $zip.CreateEntry('classes.dex', [IO.Compression.CompressionLevel]::NoCompression)
    $dex.LastWriteTime = [DateTimeOffset]::new(2000, 1, 1, 0, 0, 0, [TimeSpan]::Zero)
    $stream = $dex.Open()
    try {
        $data = [IO.File]::ReadAllBytes("$out\classes.dex")
        $stream.Write($data, 0, $data.Length)
    } finally { $stream.Dispose() }
} finally { $zip.Dispose() }
Invoke-SmokeTool "$tools\zipalign.exe" @('-f','4',"$out\unsigned.apk","$out\aligned.apk")

if (!(Test-Path $key)) {
    if (!(Test-Path $password)) {
        [IO.File]::WriteAllText($password, [Guid]::NewGuid().ToString('N'), [Text.Encoding]::ASCII)
    }
    Invoke-SmokeTool keytool @('-genkeypair','-alias','guest-smoke','-keyalg','RSA','-keysize','2048',
        '-validity','3650','-dname','CN=OpenAVM Guest Smoke Test','-keystore',$key,
        '-storetype','PKCS12','-storepass:file',$password,'-noprompt')
}
Invoke-SmokeTool "$tools\apksigner.bat" @('sign','--ks',$key,'--ks-pass',"file:$password",
    '--v4-signing-enabled','false','--out',$package,"$out\aligned.apk")
Invoke-SmokeTool "$tools\zipalign.exe" @('-c','4',$package)
Invoke-SmokeTool "$tools\apksigner.bat" @('verify','--verbose',$package)
Invoke-SmokeTool "$tools\aapt2.exe" @('dump','permissions',$package)
Write-Output "$package ($((Get-Item $package).Length) bytes)"
Write-Output (Get-FileHash $package -Algorithm SHA256).Hash
