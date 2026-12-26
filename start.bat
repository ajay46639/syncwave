@echo off
title SyncWave Local Server
echo Installing dependencies...
python -m pip install -r requirements.txt
echo Starting SyncWave Local Server...
python server.py
pause
