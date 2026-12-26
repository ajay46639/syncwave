#!/usr/bin/env bash
set -e

echo "Setting up SyncWave host environment on Termux..."
pkg update -y
pkg install -y python ffmpeg
python -m pip install --upgrade pip
python -m pip install -r requirements.txt
echo "Starting SyncWave Local Server..."
python server.py

