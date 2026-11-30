#requires -Version 7.2
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateSet('Deploy', 'Rollback')][string]$Action,
    [Parameter(Mandatory)][ValidatePattern('^srv-[a-z0-9]+$')][string]$ServiceId,
    [string]$Revision,
    [string]$DeployId,
    [string]$GitHubRepository = 'sakkutify/trackwaypay',
    [string]$GitHubCli = 'gh'
)

$ErrorActionPreference = 'Stop'
if ([string]::IsNullOrWhiteSpace($env:RENDER_API_KEY)) { throw 'Set RENDER_API_KEY in the release environment.' }
$headers = @{ Authorization = 'Bearer ' + $env:RENDER_API_KEY }
$api = 'https://api.render.com/v1'
$servicePath = "/services/$ServiceId"

function Invoke-Render($path, $method = 'Get', $body = $null) {
    $options = @{ Uri = $api + $path; Headers = $headers; Method = $method; TimeoutSec = 45 }
    if ($null -ne $body) {
        $options.ContentType = 'application/json'
        $options.Body = ConvertTo-Json -InputObject $body -Depth 6 -Compress
    }
    Invoke-RestMethod @options
}

function Confirm-Ci([string]$sha, [string]$branch) {
    if ($sha -cnotmatch '^[0-9a-f]{40}$') { throw 'Use a full commit SHA.' }
    $runsJson = & $GitHubCli run list --repo $GitHubRepository --branch $branch --commit $sha --event push --limit 8 `
        --json databaseId,workflowName,headSha,status,conclusion
    if ($LASTEXITCODE -ne 0) { throw 'Could not verify GitHub CI.' }
    $run = ($runsJson | ConvertFrom-Json) | Where-Object { $_.workflowName -ceq 'TrackwayPay CI' -and $_.headSha -ceq $sha } |
        Select-Object -First 1
    if ($run.status -ne 'completed' -or $run.conclusion -ne 'success') { throw 'TrackwayPay CI has not passed for this revision.' }
    $jobsJson = & $GitHubCli run view $run.databaseId --repo $GitHubRepository --json jobs
    if ($LASTEXITCODE -ne 0) { throw 'Could not verify functional and integration jobs.' }
    $jobs = ($jobsJson | ConvertFrom-Json).jobs
    foreach ($name in 'backend', 'compose') {
        if (-not ($jobs | Where-Object { $_.name -ceq $name -and $_.conclusion -eq 'success' })) {
            throw "Required CI job did not pass: $name"
        }
    }
}

function Wait-ForRender($path, [scriptblock]$ReadStatus, [string]$success, [string[]]$pending) {
    $deadline = [DateTime]::UtcNow.AddMinutes(20)
    $previous = ''
    do {
        $resource = Invoke-Render $path
        $status = & $ReadStatus $resource
        if ($status -cne $previous) {
            Write-Host "$($resource.id) $status"
            $previous = $status
        }
        if ($status -ceq $success) { return $resource }
        if ($status -notin $pending) { throw "Render stopped with status $status." }
        Start-Sleep -Seconds 8
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "Render did not finish before the timeout. Check $path before retrying."
}

$service = Invoke-Render $servicePath
if ($service.autoDeploy -ne 'no' -and $service.autoDeployTrigger -ne 'off') { throw 'Disable automatic deploys first.' }
if ($Action -eq 'Deploy') {
    if ($service.repo -cne ('https://github.com/' + $GitHubRepository)) {
        throw 'The Render service is backed by a different repository.'
    }
    $branch = $service.branch
    if ([string]::IsNullOrWhiteSpace($branch)) { throw 'The Render service has no integration branch.' }
    $branchRef = ($branch.Split('/') | ForEach-Object { [Uri]::EscapeDataString($_) }) -join '/'
    $branchHead = & $GitHubCli api "repos/$GitHubRepository/git/ref/heads/$branchRef" --jq '.object.sha'
    if ($LASTEXITCODE -ne 0 -or $branchHead -cnotmatch '^[0-9a-f]{40}$') {
        throw 'Could not resolve the integration branch on GitHub.'
    }
    if ([string]::IsNullOrWhiteSpace($Revision)) { $Revision = $branchHead }
    if ($Revision -cnotmatch '^[0-9a-f]{40}$') { throw 'Use a full commit SHA.' }
    if ($Revision -cne $branchHead) {
        $relation = & $GitHubCli api "repos/$GitHubRepository/compare/$Revision...$branchHead" --jq '.status'
        if ($LASTEXITCODE -ne 0 -or $relation -cne 'ahead') {
            throw "The selected revision has not been merged into $branch."
        }
    }
    Confirm-Ci $Revision $branch
    Write-Host "Releasing $Revision from $branch"
    $deploy = Invoke-Render "$servicePath/deploys" 'Post' @{ commitId = $Revision }
} else {
    if ($DeployId -cnotmatch '^dep-[a-z0-9]+$') { throw 'Specify the previous stable deploy ID.' }
    $previous = Invoke-Render "$servicePath/deploys/$DeployId"
    if ($previous.status -notin 'live', 'deactivated' -or -not $previous.finishedAt) {
        throw 'Rollback requires a previous successful deploy of this service.'
    }
    $deploy = Invoke-Render "$servicePath/rollback" 'Post' @{ deployId = $DeployId }
}

$live = Wait-ForRender "$servicePath/deploys/$($deploy.id)" { param($item) $item.status } 'live' `
    @('created', 'queued', 'build_in_progress', 'pre_deploy_in_progress', 'update_in_progress')
if ($Action -eq 'Deploy' -and $live.commit.id -cne $Revision) { throw 'Render did not deploy the tested revision.' }
if ($Action -eq 'Rollback') {
    if (($previous.buildId -and $live.buildId -cne $previous.buildId) -or
            ($previous.commit.id -and $live.commit.id -cne $previous.commit.id)) {
        throw 'Render did not restore the requested release.'
    }
}
[pscustomobject]@{ deployId = $live.id; buildId = $live.buildId; commit = $live.commit.id; status = $live.status }
