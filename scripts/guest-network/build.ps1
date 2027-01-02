# SPDX-License-Identifier: AGPL-3.0-only
# Offline, standalone Guest fixture. Keep its local signing key out of the host build.
param([string]$Sdk = $env:ANDROID_HOME, [string]$OutputDirectory)
$ErrorActionPreference = 'Stop'
if (!$Sdk) { $Sdk = $env:ANDROID_SDK_ROOT }
if (!$Sdk) { $Sdk = Join-Path $env:USERPROFILE 'AppData\Local\Android\Sdk' }
$tools = Join-Path $Sdk 'build-tools\37.0.0'
$platform = Join-Path $Sdk 'platforms\android-37.2\android.jar'
if (!(Test-Path $platform)) { $platform = Join-Path $Sdk 'platforms\android-37\android.jar' }
$signing = [IO.Path]::GetFullPath("$PSScriptRoot\..\..\target\guest-network")
$out = if ($OutputDirectory) { [IO.Path]::GetFullPath($OutputDirectory) } else { $signing }
$package = Join-Path $out 'guest-network.apk'
$key = Join-Path $signing 'guest-network.p12'
$password = Join-Path $signing 'debug-password.txt'
if ($OutputDirectory -and (!(Test-Path -LiteralPath $key) -or !(Test-Path -LiteralPath $password))) {
    throw 'Isolated builds require the existing Guest network test signing key.'
}

function Invoke-NetworkBuildTool {
    param([string]$Tool, [string[]]$Arguments)
    & $Tool @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Tool failed with status $LASTEXITCODE" }
}

New-Item -ItemType Directory -Path "$out\classes","$out\generated" -Force | Out-Null
Invoke-NetworkBuildTool "$tools\aapt2.exe" @('compile','--dir',"$PSScriptRoot\res",'-o',"$out\res.zip")
Invoke-NetworkBuildTool "$tools\aapt2.exe" @('link','--manifest',"$PSScriptRoot\AndroidManifest.xml",
    '-I',$platform,'--java',"$out\generated",'-o',"$out\unsigned.apk","$out\res.zip")
Invoke-NetworkBuildTool javac @('--release','8','-encoding','UTF-8','-classpath',$platform,
    '-d',"$out\classes","$out\generated\org\openavm\guestnetwork\R.java",
    "$PSScriptRoot\MainActivity.java","$PSScriptRoot\DnsSample.java","$PSScriptRoot\DnsSampleTest.java",
    "$PSScriptRoot\LoopbackSample.java","$PSScriptRoot\LoopbackSampleTest.java",
    "$PSScriptRoot\CancelRegistry.java","$PSScriptRoot\CancelRegistryTest.java",
    "$PSScriptRoot\WatchedTlsFactory.java")
Invoke-NetworkBuildTool java @('-cp',"$out\classes",'org.openavm.guestnetwork.DnsSampleTest')
Invoke-NetworkBuildTool java @('-cp',"$out\classes",'org.openavm.guestnetwork.LoopbackSampleTest')
Invoke-NetworkBuildTool java @('-cp',"$out\classes",'org.openavm.guestnetwork.CancelRegistryTest')
Invoke-NetworkBuildTool java @('-cp',"$tools\lib\d8.jar",'com.android.tools.r8.D8',
    '--min-api','34','--lib',$platform,'--output',$out,
    "$out\classes\org\openavm\guestnetwork\DnsSample.class",
    "$out\classes\org\openavm\guestnetwork\CancelRegistry.class",
    "$out\classes\org\openavm\guestnetwork\LoopbackSample.class",
    "$out\classes\org\openavm\guestnetwork\LoopbackSample`$Run.class",
    "$out\classes\org\openavm\guestnetwork\LoopbackSample`$Result.class",
    "$out\classes\org\openavm\guestnetwork\MainActivity.class",
    "$out\classes\org\openavm\guestnetwork\MainActivity`$DnsCheck.class",
    "$out\classes\org\openavm\guestnetwork\WatchedTlsFactory.class")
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
