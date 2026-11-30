param([Parameter(Mandatory)][string]$RuntimeRoot,[int]$Port=18080,[string]$Java='java',[switch]$UseJavaWorker)
$ErrorActionPreference='Stop'
$cfg=@{}
Get-Content -LiteralPath (Join-Path $RuntimeRoot 'configs/.env') | ForEach-Object {
    if ($_ -match '^([A-Z_]+)=(.*)$') { $cfg[$Matches[1]]=$Matches[2] }
}
$env:SPRING_DATASOURCE_URL='jdbc:postgresql://127.0.0.1:15432/cineagent_db'
$env:SPRING_DATASOURCE_USERNAME='cineagent'
$env:SPRING_DATASOURCE_PASSWORD=$cfg.POSTGRES_PASSWORD
$env:CINEAGENT_JWT_SECRET=$cfg.SECRET_KEY
$env:CINEAGENT_FRONTEND_URL='http://127.0.0.1:13000'
$env:CINEAGENT_PYTHON_URL='http://127.0.0.1:18000'
$env:SPRING_DATA_REDIS_PORT='16379'
$env:SPRING_DATA_REDIS_TIMEOUT='200ms'
$env:SPRING_DATA_REDIS_CONNECT_TIMEOUT='200ms'
$env:CINEAGENT_JAVA_WORKER=[string][bool]$UseJavaWorker
$env:CINEAGENT_SEARCH_URL='http://127.0.0.1:19200'
$env:SERVER_PORT=[string]$Port
$env:SERVER_ADDRESS='127.0.0.1'
$jar=Join-Path (Split-Path $PSScriptRoot -Parent) 'java-backend/target/cineagent-java-0.1.0.jar'
& $Java "-Dcineagent.java-worker=$($UseJavaWorker.IsPresent.ToString().ToLowerInvariant())" "-Dcineagent.search-url=http://127.0.0.1:19200" -jar $jar
exit $LASTEXITCODE




