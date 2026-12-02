[CmdletBinding()]
param([switch]$Preview,[string]$Sdk="$env:LOCALAPPDATA\Android\Sdk",[string]$Jdk='C:\Program Files\Java\jdk-17',[string]$OutputDir)
Set-StrictMode -Version Latest
$ErrorActionPreference='Stop'
if(-not $OutputDir){$OutputDir=Join-Path $PSScriptRoot 'build-isolated'}
$OutputDir=[IO.Path]::GetFullPath($OutputDir)
$env:JAVA_HOME=$Jdk; $env:Path=(Join-Path $Jdk 'bin')+';'+$env:Path
$bt=Join-Path $Sdk 'build-tools\36.0.0'
$jar=Join-Path $Sdk 'platforms\android-36\android.jar'
$src=Join-Path $PSScriptRoot 'app\src\main'
$layout=Join-Path $OutputDir $(if($Preview){'preview-work'}else{'production-work'})
foreach($d in @($OutputDir,$layout,'gen','classes','dex','tmp')){
 $absolute=if([IO.Path]::IsPathRooted($d)){$d}else{Join-Path $layout $d}
 New-Item -ItemType Directory -Path $absolute -Force | Out-Null
}
$env:TEMP=Join-Path $layout 'tmp'; $env:TMP=$env:TEMP
function Run([string]$file,[string[]]$arguments){
 & $file @arguments
 if($LASTEXITCODE -ne 0){throw "Build failed: $file ($LASTEXITCODE)"}
}
$manifest=Join-Path $src 'AndroidManifest.xml'
$linkExtra=@()
if($Preview){
 $xml=[IO.File]::ReadAllText($manifest)
 $xml=$xml.Replace('package="com.rmtt.controller"','package="com.rmtt.controller.preview"').Replace('android:name=".MainActivity"','android:name="com.rmtt.controller.MainActivity"').Replace('android:label="@string/app_name"','android:label="RMTT Offline Preview"')
 $xml=[regex]::Replace($xml,'\s*<uses-permission android:name="android.permission.(INTERNET|REQUEST_INSTALL_PACKAGES|CHANGE_WIFI_STATE|ACCESS_FINE_LOCATION)" />','')
 $manifest=Join-Path $layout 'AndroidManifest.xml'
 [IO.File]::WriteAllText($manifest,$xml)
 $linkExtra=@('--custom-package','com.rmtt.controller')
}
$resources=Join-Path $layout 'resources.zip'
$base=Join-Path $layout 'base.apk'
Run "$bt\aapt2.exe" @('compile','--dir',"$src\res",'-o',$resources)
Run "$bt\aapt2.exe" (@('link','-o',$base,'-I',$jar,'--manifest',$manifest,$resources,'--java',"$layout\gen")+$linkExtra)
$java=@(Get-ChildItem -LiteralPath "$src\java","$layout\gen" -Filter '*.java' -Recurse | ForEach-Object FullName)
Run "$Jdk\bin\javac.exe" (@('-encoding','UTF-8','-source','17','-target','17','-classpath',$jar,'-d',"$layout\classes")+$java)
Run "$Jdk\bin\jar.exe" @('--create','--file',"$layout\classes.jar",'-C',"$layout\classes",'.')
Run "$bt\d8.bat" @('--release','--lib',$jar,'--min-api','24','--output',"$layout\dex","$layout\classes.jar")
Run "$Jdk\bin\jar.exe" @('--update','--file',$base,'-C',"$layout\dex",'classes.dex')
Run "$bt\zipalign.exe" @('-f','-p','4',$base,"$layout\aligned.apk")
$key=Join-Path $layout 'disposable-build-signing.keystore'
if(-not (Test-Path -LiteralPath $key)){
 Run "$Jdk\bin\keytool.exe" @('-genkeypair','-keystore',$key,'-storepass','android','-keypass','android','-alias','androiddebugkey','-dname','CN=RMTT Isolated Test Build,O=Local,C=TW','-keyalg','RSA','-keysize','2048','-validity','1000')
}
$apk=Join-Path $OutputDir $(if($Preview){'RMTT-Offline-Preview-1.35.apk'}else{'RMTT-1.35-Isolated.apk'})
Run "$bt\apksigner.bat" @('sign','--ks',$key,'--ks-pass','pass:android','--out',$apk,"$layout\aligned.apk")
Run "$bt\apksigner.bat" @('verify','--verbose',$apk)
Get-FileHash -Algorithm SHA256 -LiteralPath $apk
