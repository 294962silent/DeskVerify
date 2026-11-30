Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$script:runLabel = 'io.deskverify.support-eval.run'
$script:composeLabel = 'com.docker.compose.project'
$script:services = @('mysql', 'redis', 'backend', 'worker', 'frontend')
$script:volumes = @('mysql-data', 'redis-data', 'backend-data')
$script:dockerHost = 'npipe:////./pipe/dockerDesktopLinuxEngine'
$script:models = [ordered]@{
    'EchoMindJava/models/bge-small-zh-v1.5/model.onnx' = 'e256a606233996478f0eb6c99c9814e3797043d4a5563b4646b10929546196e5'
    'EchoMindJava/models/bge-small-zh-v1.5/tokenizer.json' = '48cea5d44424912a6fd1ea647bf4fe50b55ab8b1e5879c3275f80e339e8fae26'
}

function Assert-EvalProject([string]$Project, [string]$RunId) {
    if ($RunId -cnotmatch '^[0-9a-f]{16}$' -or $Project -cne "deskverify-eval-$RunId") {
        throw 'Expected a run-specific DeskVerify evaluation project.'
    }
}

function Assert-EvalLoopbackOrigin([string]$Origin) {
    $uri = $null
    if ($Origin -cnotmatch '^http://127\.0\.0\.1:([1-9][0-9]{0,4})/?$' -or
        ![uri]::TryCreate($Origin, [UriKind]::Absolute, [ref]$uri) -or $uri.Port -lt 1024) {
        throw 'Only explicit nonprivileged IPv4 HTTP loopback origins are permitted.'
    }
    $Origin.TrimEnd('/')
}

function Assert-EvalNewResources {
    param([string]$Project, [string]$RunId, [string[]]$ContainerNames = @(),
        [string[]]$VolumeNames = @(), [string[]]$NetworkNames = @())
    Assert-EvalProject $Project $RunId
    $prefix = '^/?' + [regex]::Escape($Project) + '(?:[-_]|$)'
    if (@($ContainerNames + $VolumeNames + $NetworkNames | Where-Object { $_ -match $prefix }).Count) {
        throw 'Evaluation project resource collision; do not adopt existing resources.'
    }
}

function Assert-EvalNoReparsePoint([string]$Path) {
    $current = [IO.Path]::GetFullPath($Path)
    while ($current) {
        $item = Get-Item -LiteralPath $current -Force -ErrorAction SilentlyContinue
        if ($null -ne $item -and ($item.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
            throw 'Reparse points are not allowed in evaluation paths.'
        }
        $current = [IO.Path]::GetDirectoryName($current)
    }
}

function Assert-EvalPrivateEnvPath([string]$PrivatePath, [string]$EnvFile) {
    $root = [IO.Path]::GetFullPath($PrivatePath)
    $path = [IO.Path]::GetFullPath($EnvFile)
    if (![string]::Equals($path, (Join-Path $root 'compose.env'), [StringComparison]::OrdinalIgnoreCase)) {
        throw 'Only the evaluation private Compose env path is allowed.'
    }
    Assert-EvalNoReparsePoint $path
    return $path
}

function Invoke-EvalProcess {
    param([string]$Executable, [string[]]$Arguments, [string]$WorkDirectory,
        [int]$TimeoutSeconds = 30, [string]$InputText = '', [switch]$AllowFailure)
    $start = [Diagnostics.ProcessStartInfo]::new($Executable)
    $start.UseShellExecute = $false
    $start.CreateNoWindow = $true
    $start.WorkingDirectory = $WorkDirectory
    $start.RedirectStandardOutput = $true
    $start.RedirectStandardError = $true
    $start.RedirectStandardInput = $true
    $start.StandardOutputEncoding = [Text.Encoding]::UTF8
    $start.StandardErrorEncoding = [Text.Encoding]::UTF8
    $start.StandardInputEncoding = [Text.UTF8Encoding]::new($false)
    foreach ($argument in $Arguments) { $start.ArgumentList.Add($argument) }
    foreach ($name in @($start.Environment.Keys)) {
        if ($name -match '^(?:COMPOSE_|DOCKER_|BUILDX_|BUILDKIT_|ECHOMIND_|SPRING_|RAG_|LLM_|DEEPSEEK_|ANTHROPIC_|OPENAI_|MYSQL_|REDIS_|JAVA_OPTS$|BACKEND_PORT$|FRONTEND_PORT$|ALL_PROXY$|HTTP_PROXY$|HTTPS_PROXY$|NO_PROXY$|GIT_)') {
            $null = $start.Environment.Remove($name)
        }
    }
    $process = [Diagnostics.Process]::Start($start)
    try {
        $stdout = $process.StandardOutput.ReadToEndAsync()
        $stderr = $process.StandardError.ReadToEndAsync()
        $inputTask = $process.StandardInput.WriteAsync($InputText)
        $clock = [Diagnostics.Stopwatch]::StartNew()
        if (!$inputTask.Wait($TimeoutSeconds * 1000)) { throw 'Evaluation subprocess input timed out.' }
        $process.StandardInput.Close()
        if (!$process.WaitForExit([int][Math]::Max(1, $TimeoutSeconds * 1000 - $clock.ElapsedMilliseconds))) {
            throw 'Evaluation subprocess timed out.'
        }
        $text = $stdout.GetAwaiter().GetResult()
        $null = $stderr.GetAwaiter().GetResult()
        if ($process.ExitCode -ne 0 -and !$AllowFailure) {
            throw "Evaluation subprocess exited $($process.ExitCode); its raw output was withheld."
        }
        return [ordered]@{ exitCode = $process.ExitCode; output = $text }
    } finally {
        if (!$process.HasExited) {
            $process.Kill($true)
            $process.WaitForExit()
        }
        $process.Dispose()
    }
}

function Get-EvalTextHash([string]$Text) {
    [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes($Text))).ToLowerInvariant()
}

function Test-EvalApprovedBuildInput([string]$Path) {
    if ($Path -cnotmatch '^[A-Za-z0-9_./-]+$' -or $Path -match '(^|/)(?:\.{1,2}|\.env[^/]*|\.git|\.deskverify|target|dist|node_modules)(?:/|$)') {
        return $false
    }
    return $Path -cin @('compose.yml', 'EchoMindJava/pom.xml', 'EchoMindJava/Dockerfile', 'EchoMindJava/.dockerignore',
            'EchoMindFrontend/Dockerfile', 'EchoMindFrontend/.dockerignore', 'EchoMindFrontend/package.json',
            'EchoMindFrontend/package-lock.json', 'EchoMindFrontend/index.html', 'EchoMindFrontend/vite.config.js',
            'scripts/env-utils.ps1', 'scripts/generate-demo-jwt.ps1') -or
        $Path -cmatch '^EchoMindJava/(?:src/(?:main|test)/[^/].*\.(?:java|json|sql|yml|yaml|md|properties|txt)|skills/[A-Za-z0-9_-]+/SKILL\.md)$' -or
        $Path -cmatch '^EchoMindFrontend/(?:docker/(?:entrypoint\.sh|nginx\.conf)|(?:src|public)/[^/].*\.(?:vue|js|mjs|css|html|json|svg|png|jpg|ico))$'
}

function Copy-EvalBuildInputs($Run) {
    $git = (Get-Command git.exe -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
    $source = $Run.rootPath
    $top = (Invoke-EvalProcess $git @('rev-parse','--show-toplevel') $source).output.Trim()
    if ([IO.Path]::GetFullPath($top) -ine $source) { throw 'Evaluation source must be the Git checkout root.' }
    $Run.sourceCommit = (Invoke-EvalProcess $git @('rev-parse','--verify','HEAD') $source).output.Trim()
    $paths = @('compose.yml','EchoMindJava','EchoMindFrontend','scripts/env-utils.ps1','scripts/generate-demo-jwt.ps1')
    $gitPaths = (Invoke-EvalProcess $git (@('ls-files','-z','--cached','--others','--exclude-standard','--') + $paths) $source).output
    $selected = @($gitPaths.Split("`0") | Where-Object { Test-EvalApprovedBuildInput $_ } | Sort-Object -CaseSensitive -Unique)
    foreach ($required in @('compose.yml','EchoMindJava/pom.xml','EchoMindJava/Dockerfile','EchoMindFrontend/Dockerfile',
            'EchoMindFrontend/package-lock.json','EchoMindFrontend/docker/entrypoint.sh',
            'scripts/env-utils.ps1','scripts/generate-demo-jwt.ps1')) {
        if ($required -cnotin $selected -or !(Test-Path -LiteralPath (Join-Path $source $required) -PathType Leaf)) {
            throw 'Required evaluation build input is missing.'
        }
    }
    $records = foreach ($relative in @($selected) + @($script:models.Keys)) {
        $from = Join-Path $source $relative
        Assert-EvalNoReparsePoint $from
        if (!(Test-Path -LiteralPath $from -PathType Leaf)) {
            if ($script:models.Contains($relative)) { throw 'Required local BGE assets are missing; no automatic download was attempted.' }
            continue
        }
        $to = Join-Path $Run.snapshotPath $relative
        $null = [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($to))
        [IO.File]::Copy($from, $to, $false)
        $hash = (Get-FileHash -LiteralPath $to -Algorithm SHA256).Hash.ToLowerInvariant()
        if ($script:models.Contains($relative) -and $script:models[$relative] -cne $hash) {
            throw 'A local BGE asset does not match its pinned digest.'
        }
        "$relative $hash"
    }
    $composeText = [IO.File]::ReadAllText($Run.composePath)
    if ($composeText -match '\b(?:include|extends)\b') { throw 'Compose include and extends are not allowed in an evaluation snapshot.' }
    $Run.sourceFingerprint = Get-EvalTextHash (($records | Sort-Object -CaseSensitive) -join "`n")
    $diff = [Text.StringBuilder]::new()
    for ($index = 0; $index -lt $selected.Count; $index += 40) {
        $batch = @($selected[$index..([Math]::Min($selected.Count - 1, $index + 39))])
        $part = Invoke-EvalProcess $git (@('diff','--no-ext-diff','--no-textconv','--binary','HEAD','--') + $batch) $source
        $null = $diff.Append($part.output)
    }
    if ((Invoke-EvalProcess $git @('rev-parse','--verify','HEAD') $source).output.Trim() -cne $Run.sourceCommit) {
        throw 'Source HEAD changed during snapshot creation.'
    }
    $Run.trackedDiffSha256 = Get-EvalTextHash $diff.ToString()
}

function New-EvalRun {
    param([string]$RootPath = (Split-Path -Parent (Split-Path -Parent $PSScriptRoot)))
    $root = [IO.Path]::GetFullPath($RootPath)
    Assert-EvalNoReparsePoint $root
    $id = [guid]::NewGuid().ToString('N').Substring(0,16)
    $artifact = Join-Path $root ".deskverify/support-eval/$id"
    $private = Join-Path $artifact 'private'
    $snapshot = Join-Path $artifact 'snapshot'
    Assert-EvalNoReparsePoint $artifact
    if (Test-Path -LiteralPath $artifact) { throw 'Evaluation artifact directory already exists.' }
    foreach ($directory in @($artifact, $private, $snapshot, (Join-Path $artifact 'evidence'))) {
        $null = [IO.Directory]::CreateDirectory($directory)
    }
    if ($IsWindows) {
        $currentUser = [Security.Principal.WindowsIdentity]::GetCurrent().User
        $acl = [Security.AccessControl.DirectorySecurity]::new()
        $acl.SetOwner($currentUser)
        $acl.SetAccessRuleProtection($true, $false)
        $rule = [Security.AccessControl.FileSystemAccessRule]::new(
            $currentUser, [Security.AccessControl.FileSystemRights]::FullControl,
            [Security.AccessControl.InheritanceFlags]'ContainerInherit,ObjectInherit',
            [Security.AccessControl.PropagationFlags]::None, [Security.AccessControl.AccessControlType]::Allow)
        $acl.AddAccessRule($rule)
        Set-Acl -LiteralPath $private -AclObject $acl
    }
    $null = [IO.Directory]::CreateDirectory((Join-Path $private 'docker'))
    $run = [ordered]@{
        runId = $id; project = "deskverify-eval-$id"; rootPath = $root; artifactPath = $artifact
        privatePath = $private; snapshotPath = $snapshot
        composePath = (Join-Path $snapshot 'compose.yml'); envPath = (Join-Path $private 'compose.env')
        overridePath = (Join-Path $private 'compose.run.yml'); imageOverridePath = (Join-Path $private 'compose.images.yml')
        phaseOverridePath = ''; activeOverride = ''; stubContainerId = ''; stubImageId = ''
        origins = [ordered]@{}; imageIds = [ordered]@{}; engineId = ''; mutationAttempted = $false; browserCleanupFailed = $false
        phase = 'setup'; startedUtc = [DateTimeOffset]::UtcNow.ToString('o'); profile = 'no-external-key'
        backendSource = 'snapshot-build'
        sourceCommit = ''; sourceFingerprint = ''; trackedDiffSha256 = ''; fixtureVersion = ''; fixtureDigest = ''
    }
    return $run
}

function Invoke-EvalDocker {
    param([Parameter(Mandatory)]$Run, [Parameter(Mandatory)][string[]]$Arguments,
        [int]$TimeoutSeconds = 30, [string]$InputText = '', [switch]$AllowFailure)
    Assert-EvalProject $Run.project $Run.runId
    $clientConfig = Join-Path $Run.privatePath 'docker'
    Assert-EvalNoReparsePoint $clientConfig
    $docker = (Get-Command docker.exe -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
    Invoke-EvalProcess $docker (@('--config',$clientConfig,'--host',$script:dockerHost) + $Arguments) `
        $Run.snapshotPath -TimeoutSeconds $TimeoutSeconds -InputText $InputText -AllowFailure:$AllowFailure
}

function Assert-EvalEngine($Run) {
    $id = (Invoke-EvalDocker $Run @('info','--format','{{.ID}}|{{.OSType}}')).output.Trim()
    if ($id -cnotmatch '^[A-Za-z0-9:-]{8,}\|linux$' -or ($Run.engineId -and $id -cne $Run.engineId)) {
        throw 'The local Docker Desktop Linux engine is missing or has changed.'
    }
    $Run.engineId = $id
}

function Get-EvalDockerRows($Run, [string[]]$Arguments) {
    $output = (Invoke-EvalDocker $Run $Arguments).output
    @($output -split '\r?\n' | Where-Object { $_.Trim() } | ForEach-Object { $_.Trim() })
}

function Assert-EvalDockerResourcesAreNew($Run) {
    $project = $Run.project
    Assert-EvalNewResources -Project $project -RunId $Run.runId `
        -ContainerNames @(Get-EvalDockerRows $Run @('ps','-a','--format','{{.Names}}')) `
        -VolumeNames @(Get-EvalDockerRows $Run @('volume','ls','--format','{{.Name}}')) `
        -NetworkNames @(Get-EvalDockerRows $Run @('network','ls','--format','{{.Name}}'))
    foreach ($arguments in @(,@('ps','-aq') + ,@('volume','ls','-q') + ,@('network','ls','-q'))) {
        if (@(Get-EvalDockerRows $Run ($arguments + @('--filter',"label=$script:composeLabel=$project"))).Count) {
            throw 'Evaluation project label collision; do not adopt existing resources.'
        }
    }
}

function Initialize-EvalPrivateConfig($Run) {
    $listeners = @(
        [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
        [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
    )
    try {
        foreach ($listener in $listeners) { $listener.Start() }
        $front = $listeners[0].LocalEndpoint.Port
        $back = $listeners[1].LocalEndpoint.Port
    } finally {
        foreach ($listener in $listeners) { $listener.Stop() }
    }
    $Run.origins.frontend = Assert-EvalLoopbackOrigin "http://127.0.0.1:$front"
    $Run.origins.backend = Assert-EvalLoopbackOrigin "http://127.0.0.1:$back"
    $envPath = Assert-EvalPrivateEnvPath $Run.privatePath $Run.envPath
    if (Test-Path -LiteralPath $envPath) { throw 'Evaluation credential file already exists.' }
    $values = [ordered]@{
        MYSQL_DATABASE = 'deskverify'; ECHOMIND_DB_USERNAME = 'deskverify'
        ECHOMIND_DB_PASSWORD = [guid]::NewGuid().ToString('N')
        MYSQL_ROOT_PASSWORD = [guid]::NewGuid().ToString('N')
        REDIS_PASSWORD = [guid]::NewGuid().ToString('N')
        ECHOMIND_JWT_HMAC_SECRET = [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
        SPRING_PROFILES_ACTIVE = 'anthropic,demo'
        FRONTEND_PORT = $front; BACKEND_PORT = $back
        ANTHROPIC_API_KEY = ''; DEEPSEEK_API_KEY = ''; OPENAI_API_KEY = ''; OPENCODE_GO_API_KEY = ''
        ANTHROPIC_BASE_URL = 'http://127.0.0.1:9'; DEEPSEEK_BASE_URL = 'http://127.0.0.1:9'
    }
    . (Join-Path $Run.snapshotPath 'scripts/env-utils.ps1')
    Write-DotEnv -Path $envPath -Values $values
    $envFileYaml = (ConvertTo-Json -InputObject ($envPath.Replace('\','/')) -Compress)
    $builder = [Text.StringBuilder]::new("services:`n")
    foreach ($service in $script:services) {
        $null = $builder.AppendLine("  ${service}:").AppendLine('    container_name: !reset null').
            AppendLine("    restart: 'no'").AppendLine('    labels:').AppendLine("      ${script:runLabel}: '$($Run.runId)'")
        if ($service -cin @('backend','worker','frontend')) {
            $imageService = if ($service -ceq 'worker') { 'backend' } else { $service }
            $null = $builder.AppendLine("    image: $($Run.project)/${imageService}:candidate")
        }
        if ($service -ceq 'backend') {
            $null = $builder.AppendLine('    env_file: !override').AppendLine("      - path: $envFileYaml").
                AppendLine('        required: true').AppendLine('    networks:').AppendLine('      deskverify:').
                AppendLine('        aliases: [deskverify-backend]')
        }
    }
    $null = $builder.AppendLine('volumes:')
    foreach ($volume in $script:volumes) {
        $null = $builder.AppendLine("  ${volume}:").AppendLine("    name: $($Run.project)_$volume").
            AppendLine('    labels:').AppendLine("      ${script:runLabel}: '$($Run.runId)'")
    }
    $null = $builder.AppendLine('networks:').AppendLine('  deskverify:').
        AppendLine("    name: $($Run.project)_deskverify").AppendLine('    labels:').
        AppendLine("      ${script:runLabel}: '$($Run.runId)'")
    [IO.File]::WriteAllText($Run.overridePath, $builder.ToString())
}

function Invoke-EvalCompose {
    param([Parameter(Mandatory)]$Run, [Parameter(Mandatory)][string[]]$Arguments,
        [switch]$BuildProfile, [int]$TimeoutSeconds = 30)
    $envPath = Assert-EvalPrivateEnvPath $Run.privatePath $Run.envPath
    $prefix = @('compose','--project-directory',$Run.snapshotPath,'--env-file',$envPath,
        '-p',$Run.project,'-f',$Run.composePath,'-f',$Run.overridePath)
    if (!$BuildProfile) {
        $prefix += @('-f',$Run.imageOverridePath)
        if ($Run.phaseOverridePath) {
            if ($Run.phaseOverridePath -ine (Join-Path $Run.privatePath 'compose.phase.yml')) {
                throw 'Only the run-owned phase override is allowed.'
            }
            Assert-EvalNoReparsePoint $Run.phaseOverridePath
            $prefix += @('-f',$Run.phaseOverridePath)
        }
    }
    Invoke-EvalDocker $Run ($prefix + $Arguments) -TimeoutSeconds $TimeoutSeconds
}

function Assert-EvalComposeConfig {
    param([Parameter(Mandatory)]$Run, [Parameter(Mandatory)][Collections.IDictionary]$Config, [switch]$BuildProfile)
    Assert-EvalProject $Run.project $Run.runId
    if ($Config['name'] -cne $Run.project -or
        @($Config.services.Keys).Count -ne $script:services.Count -or
        @($Config.networks.Keys).Count -ne 1 -or @($Config.volumes.Keys).Count -ne $script:volumes.Count -or
        $Config['secrets'] -or $Config['configs']) { throw 'Unexpected rendered Compose topology.' }
    $network = $Config.networks['deskverify']
    if (!$network -or $network['external'] -or $network['name'] -cne "$($Run.project)_deskverify" -or
        $network['labels'][$script:runLabel] -cne $Run.runId -or
        $network['driver_opts'] -or $network['driver'] -notin @($null, 'bridge')) { throw 'Unexpected Compose network.' }
    foreach ($volume in $script:volumes) {
        $entry = $Config.volumes[$volume]
        if (!$entry -or $entry['external'] -or $entry['name'] -cne "$($Run.project)_$volume" -or
            $entry['labels'][$script:runLabel] -cne $Run.runId -or
            $entry['driver_opts'] -or $entry['driver'] -notin @($null,'local')) { throw 'Unexpected Compose volume.' }
    }
    $targets = @{ mysql = '/var/lib/mysql'; redis = '/data'; backend = '/app/data' }
    foreach ($service in $script:services) {
        $entry = $Config.services[$service]
        if (!$entry -or $entry['container_name'] -or $entry['network_mode'] -or $entry['privileged'] -or
            $entry['pid'] -or $entry['ipc'] -or $entry['devices'] -or $entry['cap_add'] -or $entry['security_opt'] -or
            $entry['volumes_from'] -or $entry['links'] -or $entry['external_links'] -or $entry['extra_hosts'] -or
            $entry['secrets'] -or $entry['configs'] -or $entry['post_start'] -or $entry['pre_stop'] -or $entry['provider'] -or
            $entry['restart'] -cne 'no' -or $entry['labels'][$script:runLabel] -cne $Run.runId -or
            @($entry['networks'].Keys).Count -ne 1 -or !$entry['networks'].Contains('deskverify')) {
            throw 'Unexpected service ownership or host access in rendered Compose.'
        }
        $aliases = $entry['networks']['deskverify']
        if ($service -ceq 'backend' -and (!$aliases -or @($aliases['aliases']).Count -ne 1 -or
                $aliases['aliases'][0] -cne 'deskverify-backend')) { throw 'The private frontend proxy alias is missing.' }
        $envFiles = @($entry['env_file'] | Where-Object { $null -ne $_ })
        if ($service -ceq 'backend') {
            if ($envFiles.Count -ne 1) { throw 'Only the run-owned backend env file is allowed.' }
            $null = Assert-EvalPrivateEnvPath $Run.privatePath $envFiles[0].path
            $environment = $entry['environment']
            $phaseValues = Get-EvalPhaseEnvironment $Run.activeOverride
            foreach ($name in @($environment.Keys)) {
                if ($name -match '(?i)(?:API_KEY|API_TOKEN|ACCESS_TOKEN|BASE_URL|SPRING_APPLICATION_JSON|JAVA_TOOL_OPTIONS|JDK_JAVA_OPTIONS|^RAG_)' -and
                    (!$phaseValues.Contains($name) -or "$($environment[$name])" -cne "$($phaseValues[$name])")) {
                    throw 'Unexpected provider or runtime override in the service environment.'
                }
            }
            foreach ($name in $phaseValues.Keys) {
                if ("$($environment[$name])" -cne "$($phaseValues[$name])") { throw 'Expected evaluation phase override was not rendered.' }
            }
        } elseif ($envFiles.Count) { throw 'Unexpected service env file.' }
        $mounts = @($entry['volumes'] | Where-Object { $null -ne $_ })
        if ($targets.ContainsKey($service)) {
            if ($mounts.Count -ne 1 -or $mounts[0].type -cne 'volume' -or
                $mounts[0].source -cne "$service-data" -or $mounts[0].target -cne $targets[$service]) {
                throw 'Unexpected mount in rendered Compose.'
            }
        } elseif ($mounts.Count) { throw 'Unexpected service mount.' }
        $ports = @($entry['ports'] | Where-Object { $null -ne $_ })
        if ($service -cin @('frontend','backend')) {
            $origin = [uri](Assert-EvalLoopbackOrigin $Run.origins[$service])
            $target = if ($service -ceq 'frontend') { 80 } else { 8080 }
            if ($ports.Count -ne 1 -or $ports[0].host_ip -cne '127.0.0.1' -or
                [string]$ports[0].published -cne [string]$origin.Port -or $ports[0].target -ne $target -or
                $ports[0].protocol -cne 'tcp') { throw 'Evaluation service ports must remain on their exact loopback binding.' }
        } elseif ($ports.Count) { throw 'Database, Redis and worker must have no published ports.' }
        if ($BuildProfile) {
            $expectedImage = switch ($service) {
                'mysql' { 'mysql:8.4' }
                'redis' { 'redis:7-alpine' }
                'worker' { "$($Run.project)/backend:candidate" }
                default { "$($Run.project)/${service}:candidate" }
            }
            if ($entry['image'] -cne $expectedImage) { throw 'Unexpected source build image.' }
            if ($service -cin @('backend','worker','frontend')) {
                $build = $entry['build']
                $projectFolder = if ($service -ceq 'frontend') { 'EchoMindFrontend' } else { 'EchoMindJava' }
                if (!$build -or [IO.Path]::GetFullPath($build.context) -ine (Join-Path $Run.snapshotPath $projectFolder) -or
                    $build.dockerfile -cne 'Dockerfile' -or @($build.Keys | Where-Object { $_ -notin @('context','dockerfile') }).Count) {
                    throw 'Unexpected build context or build override.'
                }
                Assert-EvalNoReparsePoint $build.context
            } elseif ($entry['build']) { throw 'Unexpected dependency build context.' }
        } elseif ($entry['build'] -or $entry['pull_policy'] -cne 'never' -or
            $entry['image'] -cne $Run.imageIds[$service] -or $entry['image'] -cnotmatch '^sha256:[a-f0-9]{64}$') {
            throw 'Runtime must use the pinned image ID, without build or pull.'
        }
    }
}

function Get-EvalComposeConfig($Run, [switch]$BuildProfile) {
    $rendered = Invoke-EvalCompose $Run @('config','--no-env-resolution','--format','json') -BuildProfile:$BuildProfile
    $config = ConvertFrom-Json -InputObject $rendered.output -AsHashtable
    Assert-EvalComposeConfig $Run $config -BuildProfile:$BuildProfile
    return $config
}

function Assert-EvalImageIds($Run) {
    foreach ($service in $script:services) {
        $reference = $Run.imageIds[$service]
        if ($reference -cnotmatch '^sha256:[a-f0-9]{64}$' -or
            (Invoke-EvalDocker $Run @('image','inspect','--format','{{.Id}}',$reference)).output.Trim() -cne $reference) {
            throw 'A pinned evaluation image is no longer present.'
        }
    }
}

function Initialize-EvalRuntime {
    param([Parameter(Mandatory)]$Run, [switch]$RenderOnly, [string]$BackendImageId = '')
    if ($Run.mutationAttempted -or $Run.engineId) { throw 'Evaluation runtime is already initialized.' }
    Assert-EvalEngine $Run
    Assert-EvalDockerResourcesAreNew $Run
    Copy-EvalBuildInputs $Run
    Initialize-EvalPrivateConfig $Run
    $null = Get-EvalComposeConfig $Run -BuildProfile
    if ($RenderOnly) { return }
    foreach ($service in @('mysql','redis')) {
        $reference = if ($service -ceq 'mysql') { 'mysql:8.4' } else { 'redis:7-alpine' }
        $result = Invoke-EvalDocker $Run @('image','inspect','--format','{{.Id}}',$reference) -AllowFailure
        if ($result.exitCode) { throw "Required local evaluation dependency image is missing: $reference." }
        $Run.imageIds[$service] = $result.output.Trim()
    }
    $buildServices = if ($BackendImageId) { @('frontend') } else { @('backend','frontend') }
    if ($BackendImageId -and $BackendImageId -cnotmatch '^sha256:[a-f0-9]{64}$') {
        throw 'The selected backend must be an immutable image ID.'
    }
    if ($BackendImageId) {
        $Run.imageIds.backend = $BackendImageId
        $Run.backendSource = 'selected-local-image'
        if ($Run.profile -cne 'citation-control') {
            $known = $false
            foreach ($directory in (Get-ChildItem -LiteralPath (Split-Path -Parent $Run.artifactPath) -Directory)) {
                if ($directory.Name -cnotmatch '^[a-f0-9]{16}$') { continue }
                $file = Join-Path $directory.FullName 'results.json'
                Assert-EvalNoReparsePoint $file
                if (!(Test-Path -LiteralPath $file -PathType Leaf)) { continue }
                try { $previous = ConvertFrom-Json -AsHashtable ([IO.File]::ReadAllText($file)) } catch { continue }
                if ($previous['imageIds'] -and $previous.imageIds['backend'] -ceq $BackendImageId -and
                    $previous['backendSource'] -ceq 'snapshot-build' -and
                    $previous['sourceFingerprint'] -ceq $Run.sourceFingerprint -and
                    $previous['sourceCommit'] -ceq $Run.sourceCommit) {
                    $known = $true
                    break
                }
            }
            if (!$known) { throw 'The selected backend is not recorded as built from the same source snapshot; use a fresh build.' }
            $Run.backendSource = 'matched-snapshot-build'
        }
    }
    $null = Invoke-EvalCompose $Run (@('build') + $buildServices) -BuildProfile -TimeoutSeconds 600
    foreach ($service in $buildServices) {
        $Run.imageIds[$service] = (Invoke-EvalDocker $Run @('image','inspect','--format','{{.Id}}',
                "$($Run.project)/${service}:candidate")).output.Trim()
    }
    $Run.imageIds.worker = $Run.imageIds.backend
    Assert-EvalImageIds $Run
    $builder = [Text.StringBuilder]::new("services:`n")
    foreach ($service in $script:services) {
        $null = $builder.AppendLine("  ${service}:").AppendLine("    image: $($Run.imageIds[$service])").
            AppendLine('    build: !reset null').AppendLine('    pull_policy: never')
    }
    [IO.File]::WriteAllText($Run.imageOverridePath, $builder.ToString())
    $null = Get-EvalComposeConfig $Run
}

function Get-EvalOwnedResources {
    param([Parameter(Mandatory)]$Run)
    Assert-EvalEngine $Run
    $containerIds = @(Get-EvalDockerRows $Run @('ps','-aq','--no-trunc','--filter',"label=$script:composeLabel=$($Run.project)"))
    $volumeNames = @(Get-EvalDockerRows $Run @('volume','ls','-q','--filter',"label=$script:composeLabel=$($Run.project)"))
    $networkIds = @(Get-EvalDockerRows $Run @('network','ls','-q','--no-trunc','--filter',"label=$script:composeLabel=$($Run.project)"))
    $containers = [ordered]@{}
    foreach ($id in $containerIds) {
        if ($id -cnotmatch '^[a-f0-9]{64}$') { throw 'Unexpected container identifier.' }
        $format = '{{json .Name}}|{{json .Config.Labels}}|{{json .Image}}|{{json .State}}|{{json .Mounts}}|{{json .NetworkSettings.Networks}}|{{json .HostConfig.PortBindings}}'
        $info = (Invoke-EvalDocker $Run @('container','inspect','--format',$format,$id)).output.Trim()
        $parts = @($info -split '\|', 7 | ForEach-Object { ConvertFrom-Json -InputObject $_ -AsHashtable -NoEnumerate })
        $name = $parts[0]
        $labels = $parts[1]
        $image = $parts[2]
        $state = $parts[3]
        $mounts = $parts[4]
        $networks = $parts[5]
        $bindings = $parts[6]
        $service = $labels['com.docker.compose.service']
        if ($service -cnotin $script:services -or $containers.Contains($service) -or
            $labels[$script:composeLabel] -cne $Run.project -or $labels[$script:runLabel] -cne $Run.runId -or
            $name -cne "/$($Run.project)-${service}-1" -or $image -cne $Run.imageIds[$service]) {
            throw 'Unverified container in evaluation project; refusing to operate on it.'
        }
        if (@($networks.Keys).Count -ne 1 -or !$networks.Contains("$($Run.project)_deskverify")) {
            throw 'Unexpected network on evaluation container.'
        }
        $target = switch ($service) { 'mysql' { '/var/lib/mysql' }; 'redis' { '/data' }; 'backend' { '/app/data' } }
        if ($target) {
            if (@($mounts).Count -ne 1 -or $mounts[0].Type -cne 'volume' -or $mounts[0].Destination -cne $target -or
                $mounts[0].Name -cne "$($Run.project)_$service-data") { throw 'Unexpected mount on evaluation container.' }
        } elseif (@($mounts).Count) { throw 'Unexpected mount on evaluation container.' }
        if ($service -cin @('frontend','backend')) {
            $key = if ($service -ceq 'frontend') { '80/tcp' } else { '8080/tcp' }
            $port = [string]([uri](Assert-EvalLoopbackOrigin $Run.origins[$service])).Port
            if (@($bindings.Keys).Count -ne 1 -or @($bindings[$key]).Count -ne 1 -or
                $bindings[$key][0].HostIp -cne '127.0.0.1' -or $bindings[$key][0].HostPort -cne $port) {
                throw 'Actual evaluation container host port is not the expected loopback binding.'
            }
        } elseif ($bindings -and $bindings.Count) { throw 'Unexpected actual published service port.' }
        $containers[$service] = [ordered]@{ id = $id; running = [bool]$state.Running; status = $state.Status;
            health = $(if ($state['Health']) { $state.Health.Status } else { '' }) }
    }
    foreach ($name in $volumeNames) {
        if ($name -cnotin @($script:volumes | ForEach-Object { "$($Run.project)_$_" })) { throw 'Unexpected project volume name.' }
        $labels = ConvertFrom-Json -AsHashtable -InputObject (Invoke-EvalDocker $Run @('volume','inspect','--format','{{json .Labels}}',$name)).output
        if ($labels[$script:composeLabel] -cne $Run.project -or $labels[$script:runLabel] -cne $Run.runId) {
            throw 'Unverified durable volume; refusing to operate on the project.'
        }
    }
    foreach ($id in $networkIds) {
        if ($id -cnotmatch '^[a-f0-9]{64}$') { throw 'Unexpected network identifier.' }
        $format = '{{json .Name}}|{{json .Labels}}'
        $parts = @((Invoke-EvalDocker $Run @('network','inspect','--format',$format,$id)).output.Trim() -split '\|' |
            ForEach-Object { ConvertFrom-Json -InputObject $_ -AsHashtable })
        if ($parts[0] -cne "$($Run.project)_deskverify" -or $parts[1][$script:composeLabel] -cne $Run.project -or
            $parts[1][$script:runLabel] -cne $Run.runId) { throw 'Unverified project network.' }
    }
    return [ordered]@{ containers = $containers; retainedVolumes = $volumeNames; networkIds = $networkIds }
}

function Assert-EvalRuntimeCredentials($Run) {
    . (Join-Path $Run.snapshotPath 'scripts/env-utils.ps1')
    $configured = Read-DotEnv -Path (Assert-EvalPrivateEnvPath $Run.privatePath $Run.envPath)
    foreach ($name in @('ANTHROPIC_API_KEY','DEEPSEEK_API_KEY','OPENAI_API_KEY','OPENCODE_GO_API_KEY')) {
        if (!$configured.Contains($name) -or $configured[$name] -cne '') {
            throw 'The baseline requires all external model credentials to be blank.'
        }
    }
    foreach ($name in @('ANTHROPIC_BASE_URL','DEEPSEEK_BASE_URL')) {
        if ($configured[$name] -cne 'http://127.0.0.1:9') { throw 'The baseline requires disabled local model endpoints.' }
    }
}

function Get-EvalPhaseEnvironment([string]$Name) {
    switch -CaseSensitive ($Name) {
        'verifier' {
            return [ordered]@{ SPRING_PROFILES_ACTIVE = 'deepseek,demo'
                DEEPSEEK_BASE_URL = 'http://deskverify-eval-model:8765'; DEEPSEEK_API_KEY = 'deskverify-fixture-only' }
        }
        'vector-fault' {
            return [ordered]@{ RAG_EMBEDDING_MODEL_PATH = '/app/models/deskverify-evaluation-model-missing.onnx' }
        }
        default { return [ordered]@{} }
    }
}

function Set-EvalPhaseOverride($Run, [string]$Name) {
    $values = Get-EvalPhaseEnvironment $Name
    $Run.activeOverride = ''
    $Run.phaseOverridePath = ''
    if (!$values.Count) { return }
    $privateFile = Join-Path $Run.privatePath 'compose.phase.yml'
    Assert-EvalNoReparsePoint $privateFile
    $lines = @('services:', '  backend:', '    environment:')
    foreach ($key in $values.Keys) { $lines += "      ${key}: '$($values[$key])'" }
    [IO.File]::WriteAllLines($privateFile, [string[]]$lines)
    $Run.phaseOverridePath = $privateFile
    $Run.activeOverride = $Name
}

function Invoke-EvalHttp {
    param([Parameter(Mandatory)][string]$Origin, [Parameter(Mandatory)][string]$Path,
        [ValidateSet('GET','POST','PUT','DELETE')][string]$Method = 'GET',
        [string]$Token = '', [string]$IdempotencyKey = '', [object]$Body = $null, [int]$TimeoutSeconds = 5)
    $origin = Assert-EvalLoopbackOrigin $Origin
    if ($Path -cnotmatch '^/(?:[A-Za-z0-9_./-]+(?:\?[A-Za-z0-9_=&%.:-]+)?)?$' -or $Path -match '//|(?:^|/)\.\.(?:/|$)') {
        throw 'Only local API routes are allowed.'
    }
    $headers = @{}
    if ($Token) { $headers.Authorization = "Bearer $Token" }
    if ($IdempotencyKey) {
        if ($IdempotencyKey -cnotmatch '^[a-zA-Z0-9_-]{1,128}$') { throw 'Invalid evaluation idempotency key.' }
        $headers['Idempotency-Key'] = $IdempotencyKey
    }
    $request = @{ Uri = "$origin$Path"; Method = $Method; Headers = $headers; NoProxy = $true; MaximumRedirection = 0
        SkipHttpErrorCheck = $true; TimeoutSec = $TimeoutSeconds; ErrorAction = 'Stop' }
    if ($null -ne $Body) { $request.ContentType = 'application/json; charset=utf-8'; $request.Body = ConvertTo-Json -InputObject $Body -Depth 10 -Compress }
    try {
        $response = Invoke-WebRequest @request
        $content = $response.Content
        if ($content -is [byte[]]) { $content = [Text.Encoding]::UTF8.GetString($content) }
        return [ordered]@{ status = [int]$response.StatusCode; content = [string]$content }
    } catch {
        throw 'Evaluation loopback HTTP request failed; raw response withheld.'
    }
}

function Set-EvalPhase {
    param([Parameter(Mandatory)]$Run, [ValidateSet('healthy','verifier','vector-fault','worker-fault')][string]$Name,
        [int]$TimeoutSeconds = 120)
    if (!$Run.engineId -or !$Run.imageOverridePath -or ![IO.File]::Exists($Run.imageOverridePath)) {
        throw 'Initialize and pin the evaluation runtime before starting containers.'
    }
    if ($Name -cne 'healthy' -and (!$Run.mutationAttempted -or $Run.phase -cne 'healthy')) {
        throw 'Faults must start from an independently verified healthy phase.'
    }
    if ($Name -ceq 'verifier' -and !$Run.stubContainerId) { throw 'The local verifier fixture is not running.' }
    Assert-EvalEngine $Run
    Assert-EvalImageIds $Run
    Assert-EvalRuntimeCredentials $Run
    $switchBackend = $Run.activeOverride -or $Name -cin @('verifier','vector-fault')
    $clock = [Diagnostics.Stopwatch]::StartNew()
    if (!$Run.mutationAttempted) {
        Assert-EvalDockerResourcesAreNew $Run
        $null = Get-EvalComposeConfig $Run
        $Run.mutationAttempted = $true
        $null = Invoke-EvalCompose $Run @('up','-d','--no-build','--pull','never') -TimeoutSeconds $TimeoutSeconds
    } else {
        $null = Get-EvalOwnedResources $Run
        Set-EvalPhaseOverride $Run $Name
        $null = Get-EvalComposeConfig $Run
        if ($switchBackend) {
            $null = Invoke-EvalCompose $Run @('up','-d','--no-build','--pull','never','--no-deps','--force-recreate','backend') -TimeoutSeconds $TimeoutSeconds
            $null = Get-EvalOwnedResources $Run
            $null = Invoke-EvalCompose $Run @('restart','frontend') -TimeoutSeconds 30
        }
    }
    while ($clock.Elapsed.TotalSeconds -lt $TimeoutSeconds) {
        $owned = Get-EvalOwnedResources $Run
        $containers = $owned.containers
        if ($containers.Count -eq $script:services.Count -and
            @($containers.Values | Where-Object { !$_['running'] }).Count -eq 0 -and
            @('mysql','redis','frontend','worker' | Where-Object { $containers[$_].health -cne 'healthy' }).Count -eq 0) {
            try {
                $backend = Invoke-EvalHttp -Origin $Run.origins.backend -Path '/actuator/health'
                $frontend = Invoke-EvalHttp -Origin $Run.origins.frontend -Path '/'
                $proxy = Invoke-EvalHttp -Origin $Run.origins.frontend -Path '/api/java/actuator/health'
                if ($backend.status -eq 200 -and $frontend.status -eq 200 -and $proxy.status -eq 200 -and
                    ((ConvertFrom-Json -AsHashtable $backend.content).status -ceq 'UP') -and
                    ((ConvertFrom-Json -AsHashtable $proxy.content).status -ceq 'UP')) {
                    $Run.phase = $Name
                    return [ordered]@{ phase = $Name; ready = $true; elapsedMs = $clock.ElapsedMilliseconds;
                        backendHealth = 'UP'; frontendStatus = 200; workerHealth = 'healthy' }
                }
            } catch {
                # Containers can become healthy before the backend HTTP route accepts requests.
            }
        }
        Start-Sleep -Seconds 2
    }
    throw 'Evaluation services did not become ready within the configured deadline.'
}

function Stop-EvalRun {
    param([Parameter(Mandatory)]$Run)
    if (!$Run.mutationAttempted) { return [ordered]@{ verified = $true; retainedVolumes = @() } }
    if ($Run.stubContainerId) { Stop-EvalFixtureContainer $Run }
    $before = Get-EvalOwnedResources $Run
    $live = @($before.containers.Values | Where-Object running | ForEach-Object id)
    if ($live.Count) { $null = Invoke-EvalDocker $Run (@('container','stop','--time','20') + $live) -TimeoutSeconds 60 }
    $after = Get-EvalOwnedResources $Run
    $unchanged = ($before.retainedVolumes | Sort-Object) -join ','
    $retained = ($after.retainedVolumes | Sort-Object) -join ','
    return [ordered]@{ verified = (!$Run.browserCleanupFailed -and $unchanged -ceq $retained -and
            @($after.containers.Values | Where-Object running).Count -eq 0)
        retainedVolumes = @($after.retainedVolumes) }
}

function Invoke-EvalBrowser {
    param([Parameter(Mandatory)]$Run, [Parameter(Mandatory)][string]$Phase,
        [Parameter(Mandatory)][string]$ManifestPath, [int]$TimeoutSeconds = 520)
    Assert-EvalProject $Run.project $Run.runId
    if ($Phase -cnotin @('healthy','citation-control','verifier','vector-fault','vector-recovery','worker-fault')) {
        throw 'Unexpected evaluation browser phase.'
    }
    $observationFile = if ($Phase -cin @('healthy','citation-control')) { 'phase-observations.json' } else { "$Phase-observations.json" }
    $observationPath = Join-Path $Run.privatePath $observationFile
    if ($ManifestPath -ine (Join-Path $Run.privatePath 'fixture-manifest.json') -or (Test-Path -LiteralPath $observationPath)) {
        throw 'Unexpected private browser manifest or observation destination.'
    }
    Assert-EvalNoReparsePoint $ManifestPath
    $modulePath = Join-Path $Run.rootPath 'scripts/support-eval/browser.mjs'
    Assert-EvalNoReparsePoint $modulePath
    $moduleUrl = ([uri]$modulePath).AbsoluteUri | ConvertTo-Json -Compress
    $options = @{ phase = $Phase; manifestPath = $ManifestPath; observationPath = $observationPath } | ConvertTo-Json -Compress
    $ego = (Get-Command ego-browser.exe -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
    $browserFailed = $false
    try {
        $null = Invoke-EvalProcess $ego @('nodejs','-e',"await (await import($moduleUrl)).runPhase($options)") `
            $Run.snapshotPath -TimeoutSeconds $TimeoutSeconds
    } catch {
        $browserFailed = $true
    }
    if (!(Test-Path -LiteralPath $observationPath -PathType Leaf)) {
        throw 'Ego Lite did not record observations for the owned evaluation window.'
    }
    $result = ConvertFrom-Json -AsHashtable -InputObject ([IO.File]::ReadAllText($observationPath))
    if ($result['taskSpaceId'] -is [ValueType] -and [int]$result['taskSpaceId'] -gt 0) {
        $spaceId = [int]$result['taskSpaceId']
        try {
            $null = Invoke-EvalProcess $ego @('nodejs','-e',"await (await import($moduleUrl)).finishBrowserSpace($spaceId)") `
                $Run.snapshotPath -TimeoutSeconds 25
        } catch {
            $Run.browserCleanupFailed = $true
        }
    }
    if ($browserFailed -and !$result['reason']) { $result['reason'] = 'Browser subprocess ended before confirming complete observation capture.' }
    return $result
}

function Get-EvalReplayCounts {
    param([Parameter(Mandatory)]$Run, [string]$TicketId, [string]$TenantId)
    Assert-EvalProject $Run.project $Run.runId
    if ($TenantId -cne 'acme' -or ($TicketId -and $TicketId -cnotmatch '^ticket-[a-f0-9-]{36}$')) {
        throw 'Replay counts require the synthetic Acme tenant and a valid generated ticket ID.'
    }
    $owned = Get-EvalOwnedResources -Run $Run
    $mysql = $owned.containers['mysql']
    if (!$mysql -or !$mysql.running -or $mysql.health -cne 'healthy') { throw 'No verified MySQL container for the scoped replay read.' }
    $subject = "eval-$($Run.runId)-replay"
    $sql = @"
SELECT COUNT(*),
       (SELECT COUNT(*) FROM outbox_event e JOIN ticket t
          ON t.tenant_id=e.tenant_id AND t.ticket_id=e.aggregate_id
         WHERE e.tenant_id='acme' AND e.event_type='ticket.created' AND t.customer_id='customer-001' AND t.subject='$subject'),
       COALESCE(SUM(ticket_id='$TicketId'),0)
  FROM ticket WHERE tenant_id='acme' AND customer_id='customer-001' AND subject='$subject';
"@
    $command = 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --batch --skip-column-names --raw -uroot "$MYSQL_DATABASE"'
    $reply = Invoke-EvalDocker $Run @('exec','-i',$mysql.id,'sh','-c',$command) -InputText ($sql + "`n")
    if ($reply.output.Trim() -cnotmatch '^([0-9]+)\t([0-9]+)\t([0-9]+)$') {
        throw 'Replay read did not produce bounded scalar counts.'
    }
    return [ordered]@{ ticketCount = [int]$Matches[1]; createdEventCount = [int]$Matches[2]; scopedTicketCount = [int]$Matches[3] }
}

function Start-EvalFixtureContainer($Run) {
    $null = Get-EvalOwnedResources $Run
    if ($Run.stubContainerId -or $Run.phase -cne 'healthy') { throw 'A verifier fixture requires the healthy phase and a fresh container.' }
    $root = Join-Path $Run.privatePath 'provider-fixture'
    $scriptPath = Join-Path $root 'model-fixture.mjs'
    $settings = Join-Path $root 'prompts.json'
    Assert-EvalNoReparsePoint $scriptPath
    Assert-EvalNoReparsePoint $settings
    if (![IO.File]::Exists($scriptPath) -or ![IO.File]::Exists($settings)) { throw 'Verifier fixture inputs are missing.' }
    $name = "$($Run.project)-model"
    if (@(Get-EvalDockerRows $Run @('ps','-aq','--filter',"name=^/$name$")).Count) {
        throw 'Evaluation verifier container name is already in use.'
    }
    $id = (Invoke-EvalDocker $Run @('image','inspect','--format','{{.Id}}','node:22-alpine')).output.Trim()
    if ($id -cnotmatch '^sha256:[a-f0-9]{64}$') { throw 'Pinned local Node fixture image is unavailable.' }
    $Run.stubImageId = $id
    $Run.stubContainerId = (Invoke-EvalDocker $Run @('run','--detach','--pull','never','--name',$name,
        '--label',"$script:runLabel=$($Run.runId)",'--network',"$($Run.project)_deskverify",
        '--network-alias','deskverify-eval-model','--read-only','--cap-drop','ALL','--security-opt','no-new-privileges',
        '--mount',"type=bind,source=$scriptPath,target=/fixture.mjs,readonly",
        '--mount',"type=bind,source=$settings,target=/prompts.json,readonly",$id,'node','/fixture.mjs')).output.Trim()
    $null = Assert-EvalFixtureContainer $Run
}

function Assert-EvalFixtureContainer($Run) {
    Assert-EvalEngine $Run
    $id = $Run.stubContainerId
    if ($id -cnotmatch '^[0-9a-f]{64}$') { throw 'Unverified local fixture container ID.' }
    $format = '{{json .Name}}|{{json .Config.Labels}}|{{json .Image}}|{{json .HostConfig.PortBindings}}|{{json .NetworkSettings.Networks}}'
    $parts = @((Invoke-EvalDocker $Run @('container','inspect','--format',$format,$id)).output.Trim() -split '\|' |
        ForEach-Object { ConvertFrom-Json -InputObject $_ -AsHashtable })
    if ($parts[0] -cne "/$($Run.project)-model" -or $parts[1][$script:runLabel] -cne $Run.runId -or
        $parts[2] -cne $Run.stubImageId -or ($parts[3] -and $parts[3].Count) -or
        $parts[4].Count -ne 1 -or !$parts[4].Contains("$($Run.project)_deskverify")) {
        throw 'Unverified verifier fixture; refusing to operate on it.'
    }
    return $id
}

function Stop-EvalFixtureContainer($Run) {
    if (!$Run.stubContainerId) { return }
    $id = Assert-EvalFixtureContainer $Run
    $null = Invoke-EvalDocker $Run @('container','stop','--time','5',$id)
    $stillLive = @(Get-EvalDockerRows $Run @('ps','-q','--no-trunc','--filter',"id=$id"))
    if ($stillLive.Count) { throw 'The run-owned verifier fixture did not stop.' }
    $Run.stubContainerId = ''
}

Export-ModuleMember -Function Assert-EvalLoopbackOrigin, Assert-EvalNewResources, Assert-EvalPrivateEnvPath,
    Assert-EvalComposeConfig, New-EvalRun, Initialize-EvalRuntime, Invoke-EvalDocker, Invoke-EvalCompose,
    Get-EvalOwnedResources, Invoke-EvalHttp, Set-EvalPhase, Stop-EvalRun, Invoke-EvalBrowser, Get-EvalReplayCounts,
    Start-EvalFixtureContainer, Assert-EvalFixtureContainer, Stop-EvalFixtureContainer
