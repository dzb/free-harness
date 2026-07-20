@echo off
chcp.com 65001 >nul
if "%FA_API_URL%"=="" set FA_API_URL=http://localhost:8080/api
java -Dfile.encoding=UTF-8 -jar "%~dp0freeway-agent-cli-0.0.1.jar" %*
