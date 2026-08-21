@echo off
chcp 65001 >nul
title RMTT Controller
cd /d %~dp0
echo ============================================
echo   RMTT / Tello 控制台  http://127.0.0.1:8000
echo ============================================
python server.py
pause
