@echo off
title LokalFM - Personal Local Music Server
cd /d "%~dp0"
echo Menjalankan LokalFM di http://localhost:3456 ...
start "" http://localhost:3456
node server/index.js
pause
