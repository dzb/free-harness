#!/usr/bin/env pwsh
$env:FA_API_URL = if (-not $env:FA_API_URL) { "http://localhost:8080/api" } else { $env:FA_API_URL }
$jar = Join-Path (Split-Path $MyInvocation.MyCommand.Path) "freeway-agent-cli-0.0.1.jar"
java "-Dfile.encoding=UTF-8" "-jar" $jar @args
exit $LASTEXITCODE
