param([Parameter(Mandatory)][string]$RuntimeRoot,[switch]$UseJavaGateway,[switch]$UseBuiltJar)
$ErrorActionPreference = 'Stop'
$sourceRoot = Split-Path $PSScriptRoot -Parent
$runtime = (Resolve-Path -LiteralPath $RuntimeRoot).Path
$docker = Join-Path $env:LOCALAPPDATA 'Programs\DockerDesktop\resources\bin\docker.exe'
if (!(Test-Path -LiteralPath $docker)) { $docker = 'docker' }
$env:CINEAGENT_JAVA_CONTEXT = Join-Path $sourceRoot 'java-backend'
$env:CINEAGENT_JAVA_NGINX = Join-Path $sourceRoot 'configs/nginx.java.conf'
if($UseBuiltJar){$env:CINEAGENT_JAVA_DOCKERFILE='Dockerfile.jar'}
$argsCompose = @('compose','--env-file',(Join-Path $runtime 'configs/.env'),'-f',(Join-Path $runtime 'configs/compose.yaml'),'-f',(Join-Path $sourceRoot 'configs/compose.java.yaml'),'--profile','app')
& $docker @argsCompose up -d --build --no-deps java-backend
if ($LASTEXITCODE -ne 0) { throw 'Java build or startup failed' }

if ($UseJavaGateway) {
    $ready=$false
    for($attempt=0;$attempt -lt 20;$attempt++){
        try{
            $health=Invoke-RestMethod http://127.0.0.1:18080/health -TimeoutSec 2
            if($health.service -eq 'cineagent-java'){$ready=$true;break}
        }catch{}
        Start-Sleep -Seconds 1
    }
    if(!$ready){throw 'Java gateway failed readiness'}
    & $docker @argsCompose up -d --no-build --no-deps frontend
    if ($LASTEXITCODE -ne 0) { throw 'Frontend cutover failed' }
}

