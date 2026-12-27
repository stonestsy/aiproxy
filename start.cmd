@echo off
rem Start safety-proxy using safety-proxy.conf in this folder.
rem Extra arguments override the config file, e.g.  start.cmd --port=8788

setlocal
set "HERE=%~dp0"
set "LOG=%TEMP%\safety-proxy\proxy.log"

if not exist "%TEMP%\safety-proxy" mkdir "%TEMP%\safety-proxy"

rem Do not start a second instance on the same port.
for /f "tokens=5" %%p in ('netstat -ano ^| findstr /r /c:"LISTENING" ^| findstr ":8787 "') do (
    echo Port 8787 is already in use by pid %%p. Aborting.
    exit /b 1
)

start "" /b java "%HERE%Proxy.java" --log-file="%LOG%" %*
echo Started. Log: %LOG%
