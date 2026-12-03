Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

Import-Module BitsTransfer

function ConvertTo-DownloadUrl([string]$Address) {
    $addressText = $Address.Trim()
    $url = $null
    if ($addressText -match '[\x00-\x20\x7f]' -or
        -not [Uri]::TryCreate($addressText, [UriKind]::Absolute, [ref]$url) -or
        $url.Scheme -notin @('https', 'http') -or !$url.Host -or $url.UserInfo -or $url.Fragment) {
        throw 'Enter a direct HTTP or HTTPS link without embedded credentials or a fragment.'
    }
    return $url
}

function Get-FileName([Uri]$Url, [string]$SaveAs) {
    $name = $SaveAs.Trim()
    if (!$name) {
        $lastSegment = ($Url.AbsolutePath -split '/')[-1]
        $name = [Uri]::UnescapeDataString($lastSegment)
        $name = [regex]::Replace($name, '[\x00-\x1f\x7f<>:"/\\|?*]', '_').Trim(' ', '.')
        if (!$name) { $name = 'download' }
        if ($name -match '^(CON|PRN|AUX|NUL|COM[0-9\u00B9\u00B2\u00B3]|LPT[0-9\u00B9\u00B2\u00B3])\s*(\.|$)') { $name = '_' + $name }
    }
    if ($name.Length -gt 180 -or $name -match '[\x00-\x1f\x7f<>:"/\\|?*]|[. ]$' -or
        $name -match '^(CON|PRN|AUX|NUL|COM[0-9\u00B9\u00B2\u00B3]|LPT[0-9\u00B9\u00B2\u00B3])\s*(\.|$)' -or
        $name -match '^\.anything-.*\.pending$') {
        throw 'Choose a valid Windows filename up to 180 characters.'
    }
    return $name
}

function Get-LocalFolder([string]$Folder) {
    if ($Folder -notmatch '^[A-Za-z]:\\') { throw 'Choose an existing local folder.' }
    $path = [IO.Path]::GetFullPath($Folder)
    if (-not [IO.Directory]::Exists($path)) { throw 'Choose an existing local folder.' }
    return $path
}

function Get-RecordPath($Queue, $Record) { Join-Path $Queue.Directory ($Record.Id + '.json') }
function Get-StagePath($Record) { Join-Path $Record.Folder ('.anything-' + $Record.Id + '.pending') }
function Get-JobName($Record) { 'Anything Downloads v1 ' + $Record.Id }

function Save-Record($Queue, $Record) {
    $path = Get-RecordPath $Queue $Record
    $temporary = $path + '.new'
    try {
        $json = $Record | ConvertTo-Json -Compress
        [IO.File]::WriteAllText($temporary, $json, [Text.Encoding]::UTF8)
        if ([IO.File]::Exists($path)) {
            [IO.File]::Replace($temporary, $path, [System.Management.Automation.Language.NullString]::Value)
        }
        else { [IO.File]::Move($temporary, $path) }
    } finally { [IO.File]::Delete($temporary) }
}

function Open-AnythingQueue([string]$Directory) {
    $null = [IO.Directory]::CreateDirectory($Directory)
    try {
        $lock = [IO.File]::Open((Join-Path $Directory 'queue.lock'), 'OpenOrCreate', 'ReadWrite', 'None')
    } catch [IO.IOException] {
        throw 'This Anything Downloads queue is already open, or its storage is unavailable.'
    }
    $records = [ordered]@{}
    $skipped = 0
    try {
        foreach ($file in (Get-ChildItem -LiteralPath $Directory -File -Filter '*.json')) {
            try {
                $record = Get-Content -LiteralPath $file.FullName -Raw -Encoding UTF8 | ConvertFrom-Json
                if ($record.Id -cne $file.BaseName -or $record.Id -cnotmatch '^[0-9a-f]{32}$' -or
                    $record.State -notin @('Queued', 'Publishing', 'Complete', 'Cancelled', 'Interrupted') -or
                    $record.Folder -notmatch '^[A-Za-z]:\\') { throw 'Invalid queue entry.' }
                # Revalidate stored leaf names before moving anything or opening it in Explorer.
                $record.Name = Get-FileName $null $record.Name
                if ($record.PublishedName) { $record.PublishedName = Get-FileName $null $record.PublishedName }
                if ($record.PublishedName -match '[/\\]' -or $record.State -eq 'Complete' -and !$record.PublishedName) {
                    throw 'Invalid published path.'
                }
                $records.Add($record.Id, $record)
            } catch { $skipped++ }
        }
    } catch {
        $lock.Dispose()
        throw
    }
    [pscustomobject]@{ Directory = $Directory; Lock = $lock; Records = $records; Skipped = $skipped }
}

function Close-AnythingQueue($Queue) { $Queue.Lock.Dispose() }

function Add-AnythingTransfer($Queue, [string]$Address, [string]$Folder, [string]$Name) {
    $url = ConvertTo-DownloadUrl $Address
    $record = [pscustomobject]@{
        Id = [Guid]::NewGuid().ToString('N')
        Name = Get-FileName $url $Name
        Folder = Get-LocalFolder $Folder
        State = 'Queued'
        PublishedName = ''
        Bytes = [long]0
    }
    $stage = Get-StagePath $record
    if ([IO.File]::Exists($stage) -or [IO.Directory]::Exists($stage)) { throw 'The private staging name is already in use.' }
    Save-Record $Queue $record
    $Queue.Records.Add($record.Id, $record)
    try {
        $source = @{
            Source = $url.AbsoluteUri
            Destination = $stage
            DisplayName = Get-JobName $record
            TransferType = 'Download'
            Priority = 'Foreground'
            SecurityFlags = 'RedirectPolicyAllowSilent'
            Asynchronous = $true
        }
        $null = Start-BitsTransfer @source
    } catch {
        $record.State = 'Interrupted'
        Save-Record $Queue $record
        throw
    }
    return $record.Id
}

function Get-AnythingBitsJobs {
    $jobs = @{}
    foreach ($job in (Get-BitsTransfer)) {
        if ($job.DisplayName -cmatch '^Anything Downloads v1 ([0-9a-f]{32})$') {
            $jobs[$Matches[1]] = $job
        }
    }
    return $jobs
}

function Publish-Transfer($Queue, $Record, [string]$Stage) {
    $Record.Bytes = [IO.FileInfo]::new($Stage).Length
    $stem = [IO.Path]::GetFileNameWithoutExtension($Record.Name)
    $extension = [IO.Path]::GetExtension($Record.Name)
    for ($attempt = 0; $attempt -le 9999; $attempt++) {
        $leaf = if ($attempt -eq 0) { $Record.Name } else { '{0} ({1}){2}' -f $stem, $attempt, $extension }
        $destination = Join-Path $Record.Folder $leaf
        if ([IO.File]::Exists($destination) -or [IO.Directory]::Exists($destination)) { continue }
        $Record.State = 'Publishing'
        $Record.PublishedName = $leaf
        Save-Record $Queue $Record
        try { [IO.File]::Move($Stage, $destination) }
        catch [IO.IOException] {
            if ([IO.File]::Exists($destination) -or [IO.Directory]::Exists($destination)) { continue }
            throw
        }
        $Record.State = 'Complete'
        Save-Record $Queue $Record
        return
    }
    throw 'All numbered names for this file are taken. Free one name and retry saving.'
}

function Get-AnythingTransfers($Queue) {
    $jobs = Get-AnythingBitsJobs
    foreach ($record in $Queue.Records.Values) {
        $job = $jobs[$record.Id]
        $state = $record.State
        $done = $record.Bytes
        $total = $record.Bytes
        $detail = ''
        $path = ''
        if ($state -in @('Queued', 'Publishing')) {
            $stage = Get-StagePath $record
            if ($job) {
                $state = [string]$job.JobState
                $done = $job.BytesTransferred
                $total = $job.BytesTotal
                if ($state -eq 'Suspended') { $state = 'Paused' }
                if ($state -eq 'TransientError') { $state = 'Retrying' }
                if ($state -in @('Error', 'Retrying')) { $detail = [string]$job.ErrorDescription }
                if ($state -eq 'Transferred') {
                    try { Complete-BitsTransfer -BitsJob $job }
                    catch { $state = 'Save failed'; $detail = $_.Exception.Message }
                }
            }
            if ([IO.File]::Exists($stage) -and (!$job -or $state -eq 'Transferred')) {
                try {
                    Publish-Transfer $Queue $record $stage
                    $state = $record.State
                    $done = $total = $record.Bytes
                } catch { $state = 'Save failed'; $detail = $_.Exception.Message }
            } elseif (!$job -and $state -eq 'Publishing' -and $record.PublishedName -and
                [IO.File]::Exists((Join-Path $record.Folder $record.PublishedName))) {
                $record.State = $state = 'Complete'
                Save-Record $Queue $record
            } elseif (!$job) {
                $record.State = $state = 'Interrupted'
                Save-Record $Queue $record
            }
        }
        if ($state -eq 'Complete') {
            $path = Join-Path $record.Folder $record.PublishedName
            if (-not [IO.File]::Exists($path)) { $state = 'File moved or deleted'; $path = '' }
        }
        [pscustomobject]@{
            Id = $record.Id
            Name = if ($record.PublishedName) { $record.PublishedName } else { $record.Name }
            Folder = $record.Folder
            State = $state
            BytesDone = $done
            BytesTotal = $total
            Path = $path
            Detail = $detail
            CanPause = $job -and $state -in @('Queued', 'Connecting', 'Transferring', 'Retrying')
            CanResume = $job -and $state -in @('Paused', 'Error')
            CanCancel = $job -and $state -in @('Queued', 'Connecting', 'Transferring', 'Retrying', 'Paused', 'Error')
            CanRemove = !$job -and $state -in @('Complete', 'Cancelled', 'Interrupted', 'File moved or deleted')
        }
    }
}

function Set-AnythingTransfer($Queue, [string]$Id, [ValidateSet('Pause', 'Resume', 'Cancel', 'Remove')]$Action) {
    $record = $Queue.Records[$Id]
    if (!$record) { throw 'The selected download is no longer in the queue.' }
    $job = (Get-AnythingBitsJobs)[$Id]
    switch ($Action) {
        'Pause' {
            if ($job) { $null = Suspend-BitsTransfer -BitsJob $job }
        }
        'Resume' {
            if ($job) { $null = Resume-BitsTransfer -BitsJob $job -Asynchronous }
        }
        'Cancel' {
            if (!$job -or $job.JobState -in @('Transferred','Acknowledged')) { return }
            Remove-BitsTransfer -BitsJob $job -Confirm:$false
            $record.Bytes = $job.BytesTransferred
            $record.State = 'Cancelled'
            Save-Record $Queue $record
        }
        'Remove' {
            if ($job -or [IO.File]::Exists((Get-StagePath $record))) { throw 'Finish or cancel the download before removing its entry.' }
            [IO.File]::Delete((Get-RecordPath $Queue $record))
            $Queue.Records.Remove($Id)
        }
    }
}

Export-ModuleMember -Function Open-AnythingQueue, Close-AnythingQueue, Add-AnythingTransfer, Get-AnythingTransfers, Set-AnythingTransfer
