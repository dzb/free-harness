@echo off
chcp.com 65001 >nul
set FA_API_URL=http://localhost:8080/api
java -Dfile.encoding=UTF-8 -jar "%~dp0freeway-agent-cli\target\freeway-agent-cli-0.0.1.jar" %*
