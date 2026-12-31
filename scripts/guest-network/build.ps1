# SPDX-License-Identifier: AGPL-3.0-only
# Offline, standalone Guest fixture. Keep its local signing key out of the host build.
param([string]$Sdk = $env:ANDROID_HOME)
$ErrorActionPreference = 'Stop'
if (!$Sdk) { $Sdk = $env:ANDROID_SDK_ROOT }
if (!$Sdk) { $Sdk = Join-Path $env:USERPROFILE 'AppData\Local\Android\Sdk' }
$tools = Join-Path $Sdk 'build-tools\37.0.0'
$platform = Join-Path $Sdk 'platforms\android-37.2\android.jar'
if (!(Test-Path $platform)) { $platform = Join-Path $Sdk 'platforms\android-37\android.jar' }
$out = [IO.Path]::GetFullPath("$PSScriptRoot\..\..\target\guest-network")
$package = Join-Path $out 'guest-network.apk'
$key = Join-Path $out 'guest-network.p12'
$password = Join-Path $out 'debug-password.txt'

function Invoke-NetworkBuildTool {
    param([string]$Tool, [string[]]$Arguments)
    & $Tool @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Tool failed with status $LASTEXITCODE" }
}

New-Item -ItemType Directory -Path "$out\classes" -Force | Out-Null
Invoke-NetworkBuildTool javac @('--release','8','-encoding','UTF-8','-classpath',$platform,
    '-d',"$out\classes","$PSScriptRoot\MainActivity.java")
Invoke-NetworkBuildTool java @('-cp',"$tools\lib\d8.jar",'com.android.tools.r8.D8',
    '--min-api','34','--lib',$platform,'--output',$out,
    "$out\classes\org\openavm\guestnetwork\MainActivity.class",
    "$out\classes\org\openavm\guestnetwork\MainActivity`$DnsCheck.class")
Invoke-NetworkBuildTool "$tools\aapt2.exe" @('link','--manifest',"$PSScriptRoot\AndroidManifest.xml",
    '-I',$platform,'-o',"$out\unsigned.apk")
Invoke-NetworkBuildTool jar @('--update','--no-manifest','--date=2000-01-01T00:00:00Z',
    '--file',"$out\unsigned.apk",'-C',$out,'classes.dex')
Invoke-NetworkBuildTool "$tools\zipalign.exe" @('-f','4',"$out\unsigned.apk","$out\aligned.apk")

if (!(Test-Path $key)) {
    if (!(Test-Path $password)) {
        [IO.File]::WriteAllText($password, [Guid]::NewGuid().ToString('N'), [Text.Encoding]::ASCII)
    }
    Invoke-NetworkBuildTool keytool @('-genkeypair','-alias','guest-network','-keyalg','RSA','-keysize','2048',
        '-validity','3650','-dname','CN=OpenAVM Guest Network Test','-keystore',$key,
        '-storetype','PKCS12','-storepass:file',$password,'-noprompt')
}
Invoke-NetworkBuildTool "$tools\apksigner.bat" @('sign','--ks',$key,'--ks-pass',"file:$password",
    '--v4-signing-enabled','false','--out',$package,"$out\aligned.apk")
Invoke-NetworkBuildTool "$tools\zipalign.exe" @('-c','4',$package)
Invoke-NetworkBuildTool "$tools\apksigner.bat" @('verify','--verbose',$package)
Invoke-NetworkBuildTool "$tools\aapt2.exe" @('dump','permissions',$package)
Write-Output "$package ($((Get-Item $package).Length) bytes)"
Write-Output (Get-FileHash $package -Algorithm SHA256).Hash
