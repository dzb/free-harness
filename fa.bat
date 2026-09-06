@echo off
chcp.com 65001 >nul
set FA_API_URL=http://localhost:8080/api
java -Dfile.encoding=UTF-8 -jar "%~dp0free-harness-cli\target\free-harness-cli-0.1.0.jar" %*
