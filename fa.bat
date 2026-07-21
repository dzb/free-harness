@echo off
chcp.com 65001 >nul
set FA_API_URL=http://localhost:8080/api
java -Dfile.encoding=UTF-8 -jar "%~dp0jujin-agent-cli\target\jujin-agent-cli-0.0.5.jar" %*
