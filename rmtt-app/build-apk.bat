@echo off
chcp 65001 >nul
title RMTT APK Builder (manual toolchain)
setlocal enabledelayedexpansion
cd /d %~dp0

set "JAVA_HOME=C:\Program Files\Java\jdk-17"
set "PATH=%JAVA_HOME%\bin;%PATH%"
set SDK=C:\Users\admin\AppData\Local\Android\Sdk
set BT=%SDK%\build-tools\36.0.0
set PLAT=%SDK%\platforms\android-36
set AJ=%PLAT%\android.jar
set SRC=app\src\main
set OUT=%SRC%\build

echo === [1/7] aapt2 compile resources ===
if not exist %OUT% mkdir %OUT%
%BT%\aapt2.exe compile --dir %SRC%\res -o %OUT%\res.zip || goto :fail

echo === [2/7] aapt2 link ===
%BT%\aapt2.exe link -o %OUT%\base.apk -I %AJ% --manifest %SRC%\AndroidManifest.xml %OUT%\res.zip --java %OUT%\gen || goto :fail

echo === [3/7] javac ===
if not exist %OUT%\classes mkdir %OUT%\classes
javac -encoding UTF-8 -source 17 -target 17 -classpath %AJ% -d %OUT%\classes %OUT%\gen\com\rmtt\controller\R.java %SRC%\java\com\rmtt\controller\*.java || goto :fail

echo === [4/7] d8 dex ===
python -c "import zipfile,os; z=zipfile.ZipFile(r'%OUT%\classes.jar','w'); [z.write(os.path.join(r,f), os.path.relpath(os.path.join(r,f), r'%OUT%\classes').replace(os.sep,'/')) for r,_,fs in os.walk(r'%OUT%\classes') for f in fs]; z.close(); print('jar ok')" || goto :fail
if not exist %OUT%\dex mkdir %OUT%\dex
call %BT%\d8.bat --release --lib %AJ% --min-api 24 --output %OUT%\dex %OUT%\classes.jar || goto :fail

echo === [5/7] pack classes.dex into apk ===
python -c "import zipfile,sys; z=zipfile.ZipFile(r'%OUT%\base.apk','a'); z.write(r'%OUT%\dex\classes.dex','classes.dex'); z.close(); print('dex packed')" || goto :fail

echo === [6/7] zipalign ===
%BT%\zipalign.exe -f 4 %OUT%\base.apk %OUT%\aligned.apk || goto :fail

echo === [7/7] sign ===
if not exist %OUT%\debug.keystore (
  keytool -genkeypair -keystore %OUT%\debug.keystore -storepass android -keypass android ^
    -alias androiddebugkey -dname "CN=Android Debug,O=Android,C=US" -keyalg RSA -keysize 2048 -validity 10000 || goto :fail
)
%BT%\apksigner.bat sign --ks %OUT%\debug.keystore --ks-pass pass:android --out "%~dp0..\RMTT-debug.apk" %OUT%\aligned.apk || goto :fail

echo.
echo ================================================
echo  APK OK: E:\tello\RMTT-debug.apk
echo ================================================
exit /b 0

:fail
echo BUILD FAILED (see above)
exit /b 1
