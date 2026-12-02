@echo off
chcp 65001 >nul
setlocal EnableExtensions EnableDelayedExpansion
cd /d "%~dp0"

set "GRADLE_FILE=app\build.gradle.kts"
set "RELEASE_DIR=app\build\outputs\apk\release"
set "DIST_DIR=dist"
set "REPO_URL=https://github.com/pspbra/PokeC"

echo ========================================================
echo   PokeC Android Release 构建与发布工具
echo ========================================================
echo.

if not exist "%GRADLE_FILE%" (
    echo [错误] 未找到 %GRADLE_FILE%，请确认脚本位于 Android 根目录。
    goto :fail
)

:: --------------------------------------------------------
:: 步骤 1：读取并可选修改版本号
:: --------------------------------------------------------
set "VER_TMP=%TEMP%\pokec_ver_%RANDOM%.txt"
powershell -NoProfile -Command "$c = Get-Content -Raw -Encoding UTF8 '%GRADLE_FILE%'; $vn = [regex]::Match($c, 'versionName\s*=\s*\x22([^\x22]+)\x22').Groups[1].Value; $vc = [regex]::Match($c, 'versionCode\s*=\s*(\d+)').Groups[1].Value; if ($vn -and $vc) { Write-Output ('VER_NAME=' + $vn); Write-Output ('VER_CODE=' + $vc) }" > "%VER_TMP%"
for /f "usebackq tokens=1,2 delims==" %%A in ("%VER_TMP%") do (
    set "%%A=%%B"
)
del /q "%VER_TMP%" >nul 2>nul

if not defined VER_NAME (
    echo [错误] 无法从 %GRADLE_FILE% 读取 versionName。
    goto :fail
)
if not defined VER_CODE (
    echo [错误] 无法从 %GRADLE_FILE% 读取 versionCode。
    goto :fail
)

echo 当前版本信息：
echo   versionName : %VER_NAME%
echo   versionCode : %VER_CODE%
echo.

set "NEW_VER_NAME="
set /p "NEW_VER_NAME=是否修改版本号？直接回车保留 [%VER_NAME%]，或输入新 versionName（如 1.2）："
if defined NEW_VER_NAME set "NEW_VER_NAME=%NEW_VER_NAME:"=%"
if defined NEW_VER_NAME set "NEW_VER_NAME=%NEW_VER_NAME: =%"

if defined NEW_VER_NAME (
    set /a "SUGGEST_CODE=%VER_CODE%+1"
    set "NEW_VER_CODE="
    set /p "NEW_VER_CODE=请输入新的 versionCode（直接回车采用 !SUGGEST_CODE!）："
    if defined NEW_VER_CODE set "NEW_VER_CODE=!NEW_VER_CODE:"=!"
    if defined NEW_VER_CODE set "NEW_VER_CODE=!NEW_VER_CODE: =!"
    if not defined NEW_VER_CODE set "NEW_VER_CODE=!SUGGEST_CODE!"

    for /f "delims=0123456789" %%X in ("!NEW_VER_CODE!") do (
        echo [错误] versionCode 必须是正整数：!NEW_VER_CODE!
        goto :fail
    )

    set "POKEC_NEW_NAME=!NEW_VER_NAME!"
    set "POKEC_NEW_CODE=!NEW_VER_CODE!"
    powershell -NoProfile -Command "$p = '%GRADLE_FILE%'; $c = Get-Content -Raw -Encoding UTF8 $p; $c = [regex]::Replace($c, '(versionName\s*=\s*\x22)[^\x22]+(\x22)', ('${1}' + $env:POKEC_NEW_NAME + '${2}'), 1); $c = [regex]::Replace($c, '(versionCode\s*=\s*)\d+', ('${1}' + $env:POKEC_NEW_CODE), 1); [System.IO.File]::WriteAllText((Resolve-Path $p).Path, $c, (New-Object System.Text.UTF8Encoding($false)))"
    if errorlevel 1 (
        echo [错误] 更新 %GRADLE_FILE% 版本号失败。
        goto :fail
    )

    set "VER_NAME=!NEW_VER_NAME!"
    set "VER_CODE=!NEW_VER_CODE!"
    echo [成功] 已更新 %GRADLE_FILE%：versionName=!VER_NAME!, versionCode=!VER_CODE!
    echo.
)

set "TAG_NAME=v%VER_NAME%"
set "TARGET_APK=%DIST_DIR%\PokeC-%VER_NAME%.apk"

:: --------------------------------------------------------
:: 步骤 2：确认并执行 Release 编译
:: --------------------------------------------------------
echo 即将执行编译：
echo   versionName : %VER_NAME%
echo   versionCode : %VER_CODE%
echo   Release Tag : %TAG_NAME%
echo   目标产物    : %TARGET_APK%
echo.

set "DO_BUILD="
set /p "DO_BUILD=是否开始编译 Release APK？[Y/n] "
if /i "%DO_BUILD%"=="n" (
    echo 已取消编译。
    goto :done
)

echo.
echo [1/3] 正在执行 gradlew.bat :app:assembleRelease ...
call gradlew.bat :app:assembleRelease
if errorlevel 1 (
    echo.
    echo [错误] Release 编译失败（exit code=!errorlevel!）。
    goto :fail
)

:: --------------------------------------------------------
:: 步骤 3：校验签名产物并复制重命名到 dist\
:: --------------------------------------------------------
echo.
echo [2/3] 正在检查编译产物并输出到 %DIST_DIR%\ ...

set "SRC_APK="
set "IS_UNSIGNED=0"
if exist "%RELEASE_DIR%\app-release.apk" (
    set "SRC_APK=%RELEASE_DIR%\app-release.apk"
) else if exist "%RELEASE_DIR%\app-release-unsigned.apk" (
    set "IS_UNSIGNED=1"
    set "SRC_APK=%RELEASE_DIR%\app-release-unsigned.apk"
    set "TARGET_APK=%DIST_DIR%\PokeC-%VER_NAME%-unsigned.apk"
    echo [警告] 未检测到已签名产物 app-release.apk（可能缺少 keystore.properties），
    echo        仅发现未签名产物：%RELEASE_DIR%\app-release-unsigned.apk
    set "KEEP_UNSIGNED="
    set /p "KEEP_UNSIGNED=是否仍复制为 !TARGET_APK!？[y/N] "
    if /i not "!KEEP_UNSIGNED!"=="y" (
        echo 已停止复制未签名产物。
        goto :fail
    )
) else (
    echo [错误] 在 %RELEASE_DIR% 下未找到 app-release.apk 或 app-release-unsigned.apk。
    goto :fail
)

if not exist "%DIST_DIR%" mkdir "%DIST_DIR%"

if exist "%TARGET_APK%" (
    set "OVERWRITE_DIST="
    set /p "OVERWRITE_DIST=目标文件 %TARGET_APK% 已存在，是否覆盖？[Y/n] "
    if /i "!OVERWRITE_DIST!"=="n" (
        echo 已保留现有文件，跳过复制。
        goto :ask_github
    )
)

copy /y "%SRC_APK%" "%TARGET_APK%" >nul
if errorlevel 1 (
    echo [错误] 复制产物到 %TARGET_APK% 失败。
    goto :fail
)

for %%I in ("%TARGET_APK%") do set "APK_BYTES=%%~zI"
set "SIZE_TMP=%TEMP%\pokec_size_%RANDOM%.txt"
powershell -NoProfile -Command "[math]::Round(%APK_BYTES% / 1MB, 2)" > "%SIZE_TMP%"
set "APK_MB="
set /p "APK_MB=" < "%SIZE_TMP%"
del /q "%SIZE_TMP%" >nul 2>nul
echo [成功] 已生成：%TARGET_APK%（!APK_MB! MB / %APK_BYTES% 字节）

:ask_github
echo.
echo --------------------------------------------------------
echo [3/3] GitHub Release 推送确认
echo --------------------------------------------------------
if "%IS_UNSIGNED%"=="1" (
    echo [提示] 当前产物为未签名 APK，一般不建议直接作为正式 Release 发布。
)
set "DO_PUSH="
set /p "DO_PUSH=是否推送 Release (%TAG_NAME%) 到 GitHub？[y/N] "
if /i not "%DO_PUSH%"=="y" (
    echo 已跳过 GitHub 推送。本地安装包已保存在 %TARGET_APK%。
    goto :done
)

where gh >nul 2>nul
if errorlevel 1 (
    echo [错误] 未检测到 GitHub CLI（gh），请先安装并执行 gh auth login。
    echo        本地安装包已保留在 %TARGET_APK%。
    goto :fail
)

gh auth status >nul 2>nul
if errorlevel 1 (
    echo [错误] GitHub CLI 尚未登录，请先执行：gh auth login
    echo        本地安装包已保留在 %TARGET_APK%。
    goto :fail
)

echo.
echo 当前 Git 工作区状态提示：
git status -s
echo.

gh release view "%TAG_NAME%" >nul 2>nul
if not errorlevel 1 (
    echo [提示] GitHub 上已存在 Release %TAG_NAME%。
    set "DO_CLOBBER="
    set /p "DO_CLOBBER=是否覆盖上传 %TARGET_APK% 到已有 Release %TAG_NAME%？[y/N] "
    if /i not "!DO_CLOBBER!"=="y" (
        echo 已取消覆盖上传。
        goto :done
    )
    echo 正在上传 %TARGET_APK% ...
    gh release upload "%TAG_NAME%" "%TARGET_APK%" --clobber
    if errorlevel 1 (
        echo [错误] 上传附件到 GitHub Release 失败。
        goto :fail
    )
    echo [成功] 已上传更新至：%REPO_URL%/releases/tag/%TAG_NAME%
    goto :done
)

set "REL_TITLE="
set /p "REL_TITLE=请输入 Release 标题（直接回车默认 [PokeC %TAG_NAME%]）："
if defined REL_TITLE set "REL_TITLE=%REL_TITLE:"=%"
if not defined REL_TITLE set "REL_TITLE=PokeC %TAG_NAME%"

set "REL_NOTES="
set /p "REL_NOTES=请输入 Release 说明（直接回车自动生成发布说明）："
if defined REL_NOTES set "REL_NOTES=%REL_NOTES:"=%"

set "DATA_ZIP="
for /f "delims=" %%F in ('dir /b /o-d "%DIST_DIR%\PokeC-data*.zip" 2^>nul') do (
    if not defined DATA_ZIP set "DATA_ZIP=%DIST_DIR%\%%F"
)

set "INCLUDE_DATA=0"
if defined DATA_ZIP (
    set "ADD_DATA="
    set /p "ADD_DATA=检测到数据包 !DATA_ZIP!，是否一并上传？[y/N] "
    if /i "!ADD_DATA!"=="y" set "INCLUDE_DATA=1"
)

echo.
echo 即将创建并推送 GitHub Release：
echo   Tag      : %TAG_NAME%
echo   标题     : !REL_TITLE!
if defined REL_NOTES (
    echo   说明     : !REL_NOTES!
) else (
    echo   说明     : ^(自动生成^)
)
echo   附件 1   : %TARGET_APK%
if "!INCLUDE_DATA!"=="1" echo   附件 2   : !DATA_ZIP!
echo.

set "FINAL_PUSH="
set /p "FINAL_PUSH=确认发布到 GitHub？[y/N] "
if /i not "%FINAL_PUSH%"=="y" (
    echo 已取消发布到 GitHub。本地安装包已保留在 %TARGET_APK%。
    goto :done
)

echo.
echo 正在创建 GitHub Release %TAG_NAME% ...
if defined REL_NOTES (
    if "!INCLUDE_DATA!"=="1" (
        gh release create "%TAG_NAME%" "%TARGET_APK%" "!DATA_ZIP!" --title "!REL_TITLE!" --notes "!REL_NOTES!"
    ) else (
        gh release create "%TAG_NAME%" "%TARGET_APK%" --title "!REL_TITLE!" --notes "!REL_NOTES!"
    )
) else (
    if "!INCLUDE_DATA!"=="1" (
        gh release create "%TAG_NAME%" "%TARGET_APK%" "!DATA_ZIP!" --title "!REL_TITLE!" --generate-notes
    ) else (
        gh release create "%TAG_NAME%" "%TARGET_APK%" --title "!REL_TITLE!" --generate-notes
    )
)

if errorlevel 1 (
    echo [错误] 创建 GitHub Release 失败，请检查 Tag / 权限 / 网络。
    goto :fail
)

echo.
echo [成功] Release 已发布：%REPO_URL%/releases/tag/%TAG_NAME%

:done
echo.
echo 流程结束。
pause
exit /b 0

:fail
echo.
echo 流程已中止。
pause
exit /b 1
