@echo off
title SyncWave Local Server
echo Installing dependencies...
python -m pip install -r requirements.txt
echo Starting SyncWave Local Server...
start "" cmd /c "timeout /t 2 >nul & start http://127.0.0.1:8000"
python server.py
pause
