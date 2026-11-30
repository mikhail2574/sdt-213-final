[CmdletBinding()]
param(
    [Parameter(Position = 0)]
    [ValidateSet('start', 'stop', 'status', 'restart')]
    [string]$Action = 'start',
    [ValidateSet('auto', 'mailpit', 'smtp')]
    [string]$MailMode = 'auto',
    # Also start Academic Scheduling (submodule) and, unless backend/.env names a real Canvas, the local fake Canvas.
    [switch]$Integrations
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$projectRoot = Split-Path -Parent $PSScriptRoot
$backendDir = Join-Path $projectRoot 'Core_Platform_Admin_App\backend'
$frontendDir = Join-Path $projectRoot 'Core_Platform_Admin_App\frontend'
$composeFile = Join-Path $backendDir 'compose.yaml'
$runDir = Join-Path $projectRoot '.tools\run'
$stateFile = Join-Path $runDir 'state.json'
$jar = Join-Path $backendDir 'target\core-api-1.0.0.jar'
$vite = Join-Path $frontendDir 'node_modules\vite\bin\vite.js'
$schedulingDir = Join-Path $projectRoot 'Academic_Scheduling_Module\Project\scheduling'
$schedulingJar = Join-Path $schedulingDir 'target\scheduling-0.0.1-SNAPSHOT.jar'
# The Scheduling build is reproducible (fixed 1980 jar timestamps), so a stamp file records when it was built.
$schedulingStamp = Join-Path $runDir 'scheduling-build.stamp'
$fakeCanvas = Join-Path $PSScriptRoot 'fake-canvas.mjs'
$secretsFile = Join-Path $runDir 'integration-secrets.json'
$services = [ordered]@{
    backend = @{ Port = 8000; Marker = $backendDir; Process = 'java'; Url = 'http://127.0.0.1:8000/api/v1/health/readiness' }
    frontend = @{ Port = 5173; Marker = $frontendDir; Process = 'node'; Url = 'http://127.0.0.1:5173' }
    scheduling = @{ Port = 8081; Marker = $schedulingDir; Process = 'java'; Url = 'http://127.0.0.1:8081/health' }
    canvas = @{ Port = 8090; Marker = $fakeCanvas; Process = 'node'; Url = 'http://127.0.0.1:8090/health' }
}
$state = @{ backend = $null; frontend = $null; scheduling = $null; canvas = $null; mail_mode = $null; mail_config_hash = $null; integration_hash = $null }
$launcherLock = $null
$savedEnvironment = @{}
$exitCode = 0

function Say([string]$Message) { Write-Host "[dev] $Message" }

function Set-LocalEnvironment([string]$Name, [string]$Value) {
    if (-not $savedEnvironment.ContainsKey($Name)) {
        $savedEnvironment[$Name] = [Environment]::GetEnvironmentVariable($Name, 'Process')
    }
    [Environment]::SetEnvironmentVariable($Name, $Value, 'Process')
}

function Save-State {
    $state | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath $stateFile -Encoding UTF8
}

function Get-MailConfiguration {
    $values = [ordered]@{ SMTP_HOST = ''; SMTP_PORT = '587'; SMTP_USER = ''; SMTP_PASSWORD = ''; SMTP_AUTH = 'true'; SMTP_STARTTLS = 'true'; SMTP_SSL = 'false' }
    foreach ($name in @($values.Keys)) {
        $provided = [Environment]::GetEnvironmentVariable($name, 'Process')
        if ($null -ne $provided) { $values[$name] = $provided }
    }
    $configuredMode = 'mailpit'
    $envFile = Join-Path $backendDir '.env'
    if (Test-Path -LiteralPath $envFile) {
        $lineNumber = 0
        foreach ($line in Get-Content -LiteralPath $envFile) {
            $lineNumber++
            if ($line -match '^\s*(#.*)?$') { continue }
            if ($line -notmatch '^\s*([A-Z][A-Z0-9_]*)\s*=(.*)$') { throw "Invalid .env syntax on line $lineNumber. Use NAME=value." }
            $key = $Matches[1]
            $value = $Matches[2].Trim()
            if ($value.Length -ge 2 -and (($value.StartsWith('"') -and $value.EndsWith('"')) -or ($value.StartsWith("'") -and $value.EndsWith("'")))) {
                $value = $value.Substring(1, $value.Length - 2)
            }
            # Read only mail settings; never execute or expand .env contents.
            if ($key -eq 'MAIL_MODE') { $configuredMode = $value.ToLowerInvariant() }
            elseif ($values.Contains($key)) { $values[$key] = $value }
        }
    }
    $mode = if ($MailMode -eq 'auto') { $configuredMode } else { $MailMode }
    if ($mode -notin @('mailpit', 'smtp')) { throw 'MAIL_MODE must be mailpit or smtp.' }
    if ($mode -eq 'mailpit') {
        $values = [ordered]@{ SMTP_HOST = '127.0.0.1'; SMTP_PORT = '1025'; SMTP_USER = ''; SMTP_PASSWORD = ''; SMTP_AUTH = 'false'; SMTP_STARTTLS = 'false'; SMTP_SSL = 'false' }
    } else {
        if ([string]::IsNullOrWhiteSpace($values.SMTP_HOST)) { throw 'Set SMTP_HOST in backend/.env before selecting smtp mode.' }
        $smtpPort = 0
        if (-not [int]::TryParse($values.SMTP_PORT, [ref]$smtpPort) -or $smtpPort -lt 1 -or $smtpPort -gt 65535) { throw 'SMTP_PORT must be between 1 and 65535.' }
        if ($values.SMTP_HOST -in @('localhost', '127.0.0.1') -and $smtpPort -eq 1025) { throw 'SMTP still points to Mailpit. Set your real provider host and port in backend/.env.' }
        foreach ($name in @('SMTP_AUTH', 'SMTP_STARTTLS', 'SMTP_SSL')) {
            $values[$name] = $values[$name].ToLowerInvariant()
            if ($values[$name] -notin @('true', 'false')) { throw "$name must be true or false." }
        }
        if ($values.SMTP_AUTH -eq 'true' -and ([string]::IsNullOrWhiteSpace($values.SMTP_USER) -or [string]::IsNullOrWhiteSpace($values.SMTP_PASSWORD))) {
            throw 'Set SMTP_USER and SMTP_PASSWORD in backend/.env. Do not paste your password into chat.'
        }
        if ($values.SMTP_SSL -eq 'true' -and $values.SMTP_STARTTLS -eq 'true') { throw 'Use SMTP_SSL or SMTP_STARTTLS, not both.' }
    }
    $digest = [Security.Cryptography.SHA256]::Create()
    try { $hash = [BitConverter]::ToString($digest.ComputeHash([Text.Encoding]::UTF8.GetBytes(($values | ConvertTo-Json -Compress)))).Replace('-', '') }
    finally { $digest.Dispose() }
    return @{ Mode = $mode; Values = $values; Hash = $hash }
}

function Read-DotEnv {
    $values = @{}
    $envFile = Join-Path $backendDir '.env'
    if (-not (Test-Path -LiteralPath $envFile)) { return $values }
    foreach ($line in Get-Content -LiteralPath $envFile) {
        if ($line -match '^\s*(#.*)?$' -or $line -notmatch '^\s*([A-Z][A-Z0-9_]*)\s*=(.*)$') { continue }
        $value = $Matches[2].Trim()
        if ($value.Length -ge 2 -and (($value.StartsWith('"') -and $value.EndsWith('"')) -or ($value.StartsWith("'") -and $value.EndsWith("'")))) {
            $value = $value.Substring(1, $value.Length - 2)
        }
        $values[$Matches[1]] = $value
    }
    return $values
}

function New-Secret {
    $bytes = New-Object byte[] 32
    $random = [Security.Cryptography.RandomNumberGenerator]::Create()
    try { $random.GetBytes($bytes) } finally { $random.Dispose() }
    return [Convert]::ToBase64String($bytes).TrimEnd('=').Replace('+', '-').Replace('/', '_')
}

# Scheduling and Canvas settings for the backend. backend/.env wins; with -Integrations, missing values
# get local defaults: a generated Scheduling module key and the fake Canvas with a generated token.
function Get-IntegrationConfiguration {
    $names = @('SCHEDULING_MODULE_KEY', 'SCHEDULING_MODULE_URL', 'SCHEDULING_MODULE_WEB_URL', 'CANVAS_BASE_URL', 'CANVAS_API_TOKEN', 'CANVAS_ACCOUNT_ID', 'CANVAS_TIME_ZONE', 'CANVAS_AUTO_SYNC')
    $file = Read-DotEnv
    $values = [ordered]@{}
    foreach ($name in $names) { if ($file.ContainsKey($name) -and $file[$name] -ne '') { $values[$name] = $file[$name] } }
    $fake = $false
    if ($Integrations) {
        $secrets = @{}
        if (Test-Path -LiteralPath $secretsFile) {
            $saved = Get-Content -LiteralPath $secretsFile -Raw | ConvertFrom-Json
            foreach ($property in $saved.PSObject.Properties) { $secrets[$property.Name] = $property.Value }
        }
        foreach ($name in @('scheduling_key', 'canvas_token')) { if (-not $secrets[$name]) { $secrets[$name] = New-Secret } }
        $secrets | ConvertTo-Json | Set-Content -LiteralPath $secretsFile -Encoding UTF8
        if (-not $values.Contains('SCHEDULING_MODULE_KEY')) { $values.SCHEDULING_MODULE_KEY = $secrets.scheduling_key }
        if (-not $values.Contains('SCHEDULING_MODULE_URL')) { $values.SCHEDULING_MODULE_URL = 'http://127.0.0.1:8081' }
        if (-not $values.Contains('SCHEDULING_MODULE_WEB_URL')) { $values.SCHEDULING_MODULE_WEB_URL = 'http://127.0.0.1:8081/signin-callback.html' }
        if (-not $values.Contains('CANVAS_BASE_URL')) {
            $fake = $true
            $values.CANVAS_BASE_URL = 'http://127.0.0.1:8090'
            $values.CANVAS_API_TOKEN = $secrets.canvas_token
        }
    }
    if ($values.Contains('CANVAS_BASE_URL') -and -not $values.Contains('CANVAS_API_TOKEN')) { throw 'Set CANVAS_API_TOKEN in backend/.env together with CANVAS_BASE_URL.' }
    $digest = [Security.Cryptography.SHA256]::Create()
    try { $hash = [BitConverter]::ToString($digest.ComputeHash([Text.Encoding]::UTF8.GetBytes(($values | ConvertTo-Json -Compress)))).Replace('-', '') }
    finally { $digest.Dispose() }
    return @{ Values = $values; Hash = $hash; FakeCanvas = $fake }
}

# Start-Process joins ArgumentList on Windows; preserve paths containing spaces.
function Quote-Arguments([string[]]$Values) {
    return (($Values | ForEach-Object {
        if ($_.Contains('"')) { throw 'An argument contains an unsupported quote.' }
        '"' + ($_ -replace '(\\+)$', '$1$1') + '"'
    }) -join ' ')
}

function Invoke-Logged([string]$Executable, [string[]]$Values, [string]$LogName) {
    $log = Join-Path $runDir $LogName
    # Windows PowerShell treats native stderr as ErrorRecords even for successful commands.
    $ErrorActionPreference = 'Continue'
    & $Executable @Values 2>&1 | ForEach-Object { $_.ToString() } | Set-Content -LiteralPath $log
    $commandExit = $LASTEXITCODE
    if ($commandExit -ne 0) {
        Get-Content -LiteralPath $log -Tail 15 | Out-Host
        throw "Command failed (exit $commandExit). Full log: $log"
    }
}

function Find-Docker {
    $command = Get-Command docker.exe -ErrorAction SilentlyContinue
    $path = if ($command) { $command.Source } else { Join-Path $env:ProgramFiles 'Docker\Docker\resources\bin\docker.exe' }
    if (-not (Test-Path -LiteralPath $path)) { throw 'Install Docker Desktop, then run dev.cmd again.' }
    # Also makes docker-credential-desktop available when Docker is missing from PATH.
    Set-LocalEnvironment 'Path' ((Split-Path -Parent $path) + ';' + $env:Path)
    return $path
}

function Test-Docker([string]$Docker) {
    $probe = Start-Process -FilePath $Docker -ArgumentList 'info --format {{.ServerVersion}}' -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput (Join-Path $runDir 'docker-info.log') -RedirectStandardError (Join-Path $runDir 'docker-info-error.log')
    try {
        # Windows PowerShell needs an opened handle to retain ExitCode after the process exits.
        $null = $probe.Handle
        if (-not $probe.WaitForExit(4000)) {
            $probe.Kill()
            $probe.WaitForExit()
            return $false
        }
        return $probe.ExitCode -eq 0
    } finally { $probe.Dispose() }
}

function Start-Docker([string]$Docker) {
    if (Test-Docker $Docker) { return }
    $desktop = Join-Path (Split-Path -Parent (Split-Path -Parent (Split-Path -Parent $Docker))) 'Docker Desktop.exe'
    if (-not (Test-Path -LiteralPath $desktop)) { throw 'Open Docker Desktop and wait for its engine to start, then retry.' }
    Say 'Starting Docker Desktop; waiting for its engine (up to 120 seconds)...'
    Start-Process -FilePath $desktop -WindowStyle Hidden
    $timer = [Diagnostics.Stopwatch]::StartNew()
    $nextMessage = 15
    while ($timer.Elapsed.TotalSeconds -lt 120) {
        if (Test-Docker $Docker) { return }
        if ($timer.Elapsed.TotalSeconds -ge $nextMessage) {
            Say 'Docker is still starting. Check its window for setup or WSL messages.'
            $nextMessage += 15
        }
        Start-Sleep -Seconds 2
    }
    throw 'Docker engine did not become ready. Complete Docker Desktop setup or resolve the error shown in its window, then retry.'
}

function Find-Jdk([int]$Minimum = 17) {
    $candidates = @()
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
    $compiler = Get-Command javac.exe -ErrorAction SilentlyContinue
    if ($compiler) { $candidates += Split-Path -Parent (Split-Path -Parent $compiler.Source) }
    foreach ($location in @((Join-Path $env:USERPROFILE '.jdks'), (Join-Path $env:ProgramFiles 'Java'), (Join-Path $env:ProgramFiles 'Eclipse Adoptium'), (Join-Path $env:ProgramFiles 'Microsoft'))) {
        if (Test-Path -LiteralPath $location) {
            $candidates += @(Get-ChildItem -LiteralPath $location -Directory | Sort-Object Name -Descending | Select-Object -ExpandProperty FullName)
        }
    }
    foreach ($candidate in $candidates) {
        $release = Join-Path $candidate 'release'
        if ((Test-Path -LiteralPath (Join-Path $candidate 'bin\javac.exe')) -and (Test-Path -LiteralPath $release)) {
            $versionLine = Get-Content -LiteralPath $release | Where-Object { $_ -match '^JAVA_VERSION="(\d+)' } | Select-Object -First 1
            if ($versionLine -and $versionLine -match '^JAVA_VERSION="(\d+)' -and [int]$Matches[1] -ge $Minimum) { return $candidate }
        }
    }
    throw "JDK $Minimum+ was not found. Install a JDK or point JAVA_HOME to it."
}

function Get-ServiceIdentity([int]$ServicePid, [string]$Service) {
    $process = Get-Process -Id $ServicePid -ErrorAction SilentlyContinue
    $info = Get-CimInstance Win32_Process -Filter "ProcessId = $ServicePid" -ErrorAction SilentlyContinue
    if (-not $process -or -not $info -or -not $info.CommandLine) { return $null }
    $marker = $services[$Service].Marker
    $name = $services[$Service].Process
    if ($process.ProcessName -ne $name -or $info.CommandLine.IndexOf($marker, [StringComparison]::OrdinalIgnoreCase) -lt 0) { return $null }
    return @{ process_id = $ServicePid; started = $process.StartTime.ToUniversalTime().Ticks.ToString() }
}

function Get-ServiceAtPort([string]$Service, [int]$Port) {
    $owners = @(Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue | Select-Object -ExpandProperty OwningProcess -Unique)
    if ($owners.Count -eq 0) { return $null }
    if ($owners.Count -gt 1) { throw "Port $Port has multiple listeners. Close them before starting the project." }
    $identity = Get-ServiceIdentity $owners[0] $Service
    if (-not $identity) { throw "Port $Port is occupied by another application (PID $($owners[0])). The launcher will not stop it." }
    return $identity
}

function Test-Web([string]$Service) {
    try {
        $response = Invoke-WebRequest -UseBasicParsing -Uri $services[$Service].Url -TimeoutSec 3
        if ($Service -eq 'backend') { return ($response.Content | ConvertFrom-Json).status -eq 'ready' }
        if ($Service -eq 'frontend') { return $response.StatusCode -eq 200 -and $response.Content -match 'Core Platform' }
        return $response.StatusCode -eq 200
    } catch { return $false }
}

function Wait-Service([string]$Service) {
    $timer = [Diagnostics.Stopwatch]::StartNew()
    $limit = if ($Service -eq 'scheduling') { 180 } else { 90 }
    while ($timer.Elapsed.TotalSeconds -lt $limit) {
        if (Test-Web $Service) { Say "$Service is ready."; return }
        $identity = Get-ServiceIdentity ([int]$state[$Service].process_id) $Service
        if (-not $identity -or $identity.started -ne $state[$Service].started) { break }
        Start-Sleep -Seconds 2
    }
    foreach ($file in @("$Service.log", "$Service-error.log")) {
        $path = Join-Path $runDir $file
        if (Test-Path -LiteralPath $path) { Get-Content -LiteralPath $path -Tail 12 | Out-Host }
    }
    throw "$Service did not become ready. Check logs in $runDir. Run dev.cmd stop before retrying a failed process."
}

function Start-ServiceProcess([string]$Service, [string]$Executable, [string[]]$Values, [string]$WorkingDirectory) {
    $process = Start-Process -FilePath $Executable -ArgumentList (Quote-Arguments $Values) -WorkingDirectory $WorkingDirectory -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput (Join-Path $runDir "$Service.log") -RedirectStandardError (Join-Path $runDir "$Service-error.log")
    $state[$Service] = @{ process_id = $process.Id; started = $process.StartTime.ToUniversalTime().Ticks.ToString() }
    Save-State
    Wait-Service $Service
}

function Stop-Project {
    foreach ($service in @('frontend', 'scheduling', 'backend', 'canvas')) {
        $identity = $state[$service]
        if (-not $identity) {
            # Optional integration services: a foreign program on their port is simply left alone.
            if ($service -in @('scheduling', 'canvas')) { try { $identity = Get-ServiceAtPort $service $services[$service].Port } catch { $identity = $null } }
            else { $identity = Get-ServiceAtPort $service $services[$service].Port }
        }
        if ($identity) {
            $current = Get-ServiceIdentity ([int]$identity.process_id) $service
            if ($current -and $current.started -eq $identity.started) {
                Stop-Process -Id ([int]$identity.process_id)
                Say "Stopped $service (PID $($identity.process_id))."
            }
        }
        $state[$service] = $null
        Save-State
    }
    $docker = Find-Docker
    if (Test-Docker $docker) {
        Invoke-Logged $docker @('compose', '-f', $composeFile, '--profile', 'mail', 'stop') 'docker-stop.log'
        Say 'MySQL and Mailpit stopped. Database files are preserved.'
    } else { Say 'Docker engine is stopped; application processes have been stopped.' }
}

try {
    $null = New-Item -ItemType Directory -Path $runDir -Force
    try { $launcherLock = [IO.File]::Open((Join-Path $runDir 'launcher.lock'), 'OpenOrCreate', 'ReadWrite', 'None') }
    catch { throw 'Another launcher command is running. Wait for it to finish, then retry.' }
    if (Test-Path -LiteralPath $stateFile) {
        $saved = Get-Content -LiteralPath $stateFile -Raw | ConvertFrom-Json
        foreach ($key in @('backend', 'frontend', 'scheduling', 'canvas', 'mail_mode', 'mail_config_hash', 'integration_hash')) {
            if ($saved.PSObject.Properties[$key]) { $state[$key] = $saved.$key }
        }
    }
    if ($Action -eq 'status') {
        foreach ($service in $services.Keys) {
            $ready = Test-Web $service
            Say "$service ready: $ready"
        }
        $docker = Find-Docker
        if (Test-Docker $docker) { & $docker compose -f $composeFile --profile mail ps }
        else { Say 'Docker engine is not running.' }
    } else {
        # Validate credentials before restarting, so an incomplete .env leaves working servers alone.
        $mailConfiguration = if ($Action -ne 'stop') { Get-MailConfiguration } else { $null }
        $integration = if ($Action -ne 'stop') { Get-IntegrationConfiguration } else { $null }
        if ($Action -in @('stop', 'restart')) { Stop-Project }
        if ($Action -ne 'stop') {
            $jdk = Find-Jdk
            Set-LocalEnvironment 'JAVA_HOME' $jdk
            Set-LocalEnvironment 'Path' ((Join-Path $jdk 'bin') + ';' + $env:Path)
            $node = Get-Command node.exe -ErrorAction SilentlyContinue
            $npm = Get-Command npm.cmd -ErrorAction SilentlyContinue
            if (-not $node -or -not $npm) { throw 'Install Node.js 22.12+ (including npm), then retry.' }
            $nodeVersion = [version](& $node.Source -p 'process.versions.node')
            if (-not (($nodeVersion.Major -eq 20 -and $nodeVersion -ge [version]'20.19.0') -or ($nodeVersion.Major -ge 22 -and $nodeVersion -ge [version]'22.12.0'))) {
                throw "Node.js $nodeVersion is unsupported. Install Node.js 22.12+ or Node.js 20.19+."
            }
            $docker = Find-Docker
            Start-Docker $docker
            Say 'Starting MySQL and Mailpit; waiting for a successful database login...'
            Invoke-Logged $docker @('compose', '-f', $composeFile, '--profile', 'mail', 'up', '-d', '--wait', '--wait-timeout', '180') 'docker-start.log'
            # The launcher always targets the local Compose database and local mail capture.
            foreach ($entry in @{
                DATABASE_URL = 'jdbc:mysql://127.0.0.1:3306/core_platform'; DATABASE_USER = 'core_platform'; DATABASE_PASSWORD = 'core_dev_password'
                FLYWAY_USER = 'root'; FLYWAY_PASSWORD = 'local_root_password'; MAIL_ENABLED = 'true'
                EMAIL_LINK_BASE = 'http://127.0.0.1:5173/email-link'; PORT = '8000'; APP_ENV = 'development'
            }.GetEnumerator()) { Set-LocalEnvironment $entry.Key $entry.Value }
            foreach ($entry in $mailConfiguration.Values.GetEnumerator()) { Set-LocalEnvironment $entry.Key $entry.Value }
            foreach ($entry in $integration.Values.GetEnumerator()) { Set-LocalEnvironment $entry.Key $entry.Value }
            $state.backend = Get-ServiceAtPort 'backend' 8000
            $state.frontend = Get-ServiceAtPort 'frontend' 5173
            if ($state.backend -and (($state.mail_config_hash -and $state.mail_config_hash -ne $mailConfiguration.Hash) -or (-not $state.mail_config_hash -and $mailConfiguration.Mode -eq 'smtp'))) {
                throw 'Mail settings changed. Apply them with .\dev.cmd restart.'
            }
            if ($state.backend -and $state.integration_hash -and $state.integration_hash -ne $integration.Hash) {
                throw ('Integration settings changed. Apply them with .\dev.cmd restart' + $(if ($Integrations) { ' -Integrations' } else { '' }))
            }
            $state.integration_hash = $integration.Hash
            $state.mail_mode = $mailConfiguration.Mode
            $state.mail_config_hash = $mailConfiguration.Hash
            Save-State
            if ($integration.FakeCanvas) {
                $state.canvas = Get-ServiceAtPort 'canvas' 8090
                if ($state.canvas) { Say 'Reusing the fake Canvas.'; Wait-Service 'canvas' }
                else {
                    Set-LocalEnvironment 'FAKE_CANVAS_TOKEN' $integration.Values.CANVAS_API_TOKEN
                    Set-LocalEnvironment 'FAKE_CANVAS_PORT' '8090'
                    Say 'Starting the fake Canvas (local demo data)...'
                    Start-ServiceProcess 'canvas' $node.Source @($fakeCanvas) $projectRoot
                }
            }
            if ($state.backend) { Say 'Reusing the existing backend.'; Wait-Service 'backend' }
            else {
                $sourceFiles = @(Get-ChildItem -LiteralPath (Join-Path $backendDir 'src\main') -Recurse -File)
                $sourceFiles += Get-Item -LiteralPath (Join-Path $backendDir 'pom.xml')
                $newest = ($sourceFiles | Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1).LastWriteTimeUtc
                if (-not (Test-Path -LiteralPath $jar) -or (Get-Item -LiteralPath $jar).LastWriteTimeUtc -lt $newest) {
                    $mavenCommand = Get-Command mvn.cmd -ErrorAction SilentlyContinue
                    $maven = if ($mavenCommand) { $mavenCommand.Source } else { Join-Path $projectRoot '.tools\apache-maven-3.9.9\bin\mvn.cmd' }
                    if (-not (Test-Path -LiteralPath $maven)) { throw 'Maven was not found. Install Maven or put it in .tools\apache-maven-3.9.9.' }
                    Say "Building backend. First build may take a few minutes. Log: $runDir\backend-build.log"
                    Push-Location $backendDir
                    try { Invoke-Logged $maven @('-B', "-Dmaven.repo.local=$projectRoot\.tools\repository", '-DskipTests', 'package') 'backend-build.log' }
                    finally { Pop-Location }
                }
                Say 'Starting backend...'
                Start-ServiceProcess 'backend' (Join-Path $jdk 'bin\java.exe') @('-jar', $jar, '--logging.level.root=INFO', '--logging.level.org.springframework=INFO', '--logging.level.org.flywaydb=INFO') $backendDir
            }
            if ($Integrations) {
                if (-not (Test-Path -LiteralPath (Join-Path $schedulingDir 'pom.xml'))) { throw 'Academic Scheduling is missing. Run: git submodule update --init' }
                $state.scheduling = Get-ServiceAtPort 'scheduling' 8081
                if ($state.scheduling) { Say 'Reusing the existing Academic Scheduling.'; Wait-Service 'scheduling' }
                else {
                    $jdk21 = Find-Jdk 21
                    $sources = @(Get-ChildItem -LiteralPath (Join-Path $schedulingDir 'src\main') -Recurse -File) + @(Get-Item -LiteralPath (Join-Path $schedulingDir 'pom.xml'))
                    $newest = ($sources | Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1).LastWriteTimeUtc
                    if (-not (Test-Path -LiteralPath $schedulingJar) -or -not (Test-Path -LiteralPath $schedulingStamp) -or (Get-Item -LiteralPath $schedulingStamp).LastWriteTimeUtc -lt $newest) {
                        $mavenCommand = Get-Command mvn.cmd -ErrorAction SilentlyContinue
                        $maven = if ($mavenCommand) { $mavenCommand.Source } else { Join-Path $projectRoot '.tools\apache-maven-3.9.9\bin\mvn.cmd' }
                        if (-not (Test-Path -LiteralPath $maven)) { throw 'Maven was not found. Install Maven or put it in .tools\apache-maven-3.9.9.' }
                        Say "Building Academic Scheduling (JDK 21+). Log: $runDir\scheduling-build.log"
                        Set-LocalEnvironment 'JAVA_HOME' $jdk21
                        Push-Location $schedulingDir
                        try { Invoke-Logged $maven @('-B', "-Dmaven.repo.local=$projectRoot\.tools\repository", '-Dmaven.test.skip=true', 'package') 'scheduling-build.log' }
                        finally { Pop-Location; Set-LocalEnvironment 'JAVA_HOME' $jdk }
                        Set-Content -LiteralPath $schedulingStamp -Value (Get-Date -Format o)
                    }
                    $data = (Join-Path $runDir 'scheduling-data\scheduling').Replace('\', '/')
                    foreach ($entry in @{
                        SPRING_DATASOURCE_URL = "jdbc:h2:file:$data;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH"
                        SPRING_DATASOURCE_USERNAME = 'sa'; SPRING_DATASOURCE_PASSWORD = ''
                        SCHEDULING_CORE_API_URL = 'http://127.0.0.1:8000'; SCHEDULING_CORE_PORTAL_URL = 'http://127.0.0.1:5173'
                        SCHEDULING_CORE_STAFF_ENABLED = 'true'; SCHEDULING_PORT = '8081'
                    }.GetEnumerator()) { Set-LocalEnvironment $entry.Key $entry.Value }
                    Say 'Starting Academic Scheduling (core profile)...'
                    Start-ServiceProcess 'scheduling' (Join-Path $jdk21 'bin\java.exe') @('-jar', $schedulingJar, '--spring.profiles.active=core') $schedulingDir
                }
            }
            if ($state.frontend) { Say 'Reusing the existing frontend.'; Wait-Service 'frontend' }
            else {
                $lockHash = (Get-FileHash -LiteralPath (Join-Path $frontendDir 'package-lock.json') -Algorithm SHA256).Hash
                $hashFile = Join-Path $runDir 'frontend-lock.sha256'
                $oldHash = if (Test-Path -LiteralPath $hashFile) { (Get-Content -LiteralPath $hashFile -Raw).Trim() } else { '' }
                if (-not (Test-Path -LiteralPath $vite) -or $oldHash -ne $lockHash) {
                    Say "Installing frontend dependencies. Log: $runDir\frontend-install.log"
                    Push-Location $frontendDir
                    try { Invoke-Logged $npm.Source @('ci', '--no-audit', '--no-fund', '--cache', (Join-Path $projectRoot '.tools\npm-cache')) 'frontend-install.log' }
                    finally { Pop-Location }
                    Set-Content -LiteralPath $hashFile -Value $lockHash
                }
                Say 'Starting frontend...'
                Start-ServiceProcess 'frontend' $node.Source @($vite, '--host', '127.0.0.1', '--port', '5173', '--strictPort') $frontendDir
            }
            Say 'Ready! App: http://127.0.0.1:5173'
            if ($mailConfiguration.Mode -eq 'mailpit') { Say 'Email inbox: http://127.0.0.1:8025' }
            else { Say "Mail: real SMTP ($($mailConfiguration.Values.SMTP_HOST)). Set Settings > Email sender to an address authorized by that provider." }
            Say 'API docs: http://127.0.0.1:8000/docs'
            if ($Integrations) { Say 'Academic Scheduling: http://127.0.0.1:8081 (open it from the portal tile to sign in with Core)' }
            if ($integration.FakeCanvas) { Say 'Fake Canvas: http://127.0.0.1:8090 (in-memory demo data); sync it in Admin console > Integrations' }
            Say 'Admin login: admin@coreplatform.dev / admin123 (fresh demo database)'
            Say "Logs: $runDir"
            Say 'Processes run in the background. Stop them with: .\dev.cmd stop'
        }
    }
} catch {
    Write-Host "[dev] ERROR: $($_.Exception.Message)" -ForegroundColor Red
    Write-Host "[dev] Logs: $runDir"
    $exitCode = 1
} finally {
    foreach ($entry in $savedEnvironment.GetEnumerator()) {
        [Environment]::SetEnvironmentVariable($entry.Key, $entry.Value, 'Process')
    }
    if ($launcherLock) { $launcherLock.Dispose() }
}
exit $exitCode
