@echo off
setlocal
cd /d "%~dp0..\.."
echo Starting FrankRail Road Atlas Editor on http://127.0.0.1:18420/ ...
start "" "http://127.0.0.1:18420/"
python "frankrail-nav\road-editor\server.py" --host 127.0.0.1 --port 18420 %*
endlocal
