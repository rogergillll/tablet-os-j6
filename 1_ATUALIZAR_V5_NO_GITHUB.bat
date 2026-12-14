@echo off
title Atualizar Tablet OS Launcher v5.0 iPadOS no GitHub
echo ====================================================
echo   ENVIANDO TABLET OS v5.0 (iPadOS) PARA O GITHUB
echo ====================================================
echo.
cd /d "%~dp0"

git init
git config user.name "Roger"
git config user.email "rogergillll@users.noreply.github.com"
git config credential.githubAuthModes devicecode

git add -A
git commit -m "Tablet OS Launcher v5.0 - iPadOS Layout with Widgets, Floating Dock & All v4 Engine Features"
git branch -M main
git remote remove origin 2>nul
git remote add origin https://github.com/rogergillll/tablet-os-j6.git

echo.
echo Enviando arquivos para https://github.com/rogergillll/tablet-os-j6 ...
git push -u origin main --force

if %errorlevel% equ 0 (
    echo.
    echo [OK] Enviado! Abrindo a aba Actions para baixar o APK v5.0...
    start https://github.com/rogergillll/tablet-os-j6/actions
) else (
    echo.
    echo [ERRO] Nao foi possivel enviar. Verifique o login do GitHub acima.
)
pause
