@echo off
chcp.com 65001 >nul
rem 后端地址发现: FA_API_URL > %%USERPROFILE%%\.free-harness\runtime\http.port > localhost:8080
java -Dfile.encoding=UTF-8 -jar "%~dp0free-harness-cli\target\free-harness-cli-0.1.3.jar" %*
