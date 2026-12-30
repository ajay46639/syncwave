@echo off
title SyncWave - Stem Splitting Setup
echo Installing lightweight HT-Demucs ONNX stem splitter (no PyTorch needed)...
python -m pip install --upgrade pip
python -m pip install demucs-onnx soundfile numpy
echo.
echo Setup complete! Restart start.bat to enable Split Stems in SyncWave.
pause
