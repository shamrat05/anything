param(
    [Parameter(Mandatory)][ValidateSet('Start', 'Resume', 'Gui', 'Cleanup')][string]$Phase,
    [Parameter(Mandatory)][string]$TestRoot,
    [Parameter(Mandatory)][string]$BaseUrl,
    [Parameter(Mandatory)][string]$ExpectedHash
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$client = Split-Path -Parent $PSScriptRoot
$queuePath = Join-Path $TestRoot 'queue'
$payloadPath = Join-Path $TestRoot 'payload'
$null = [IO.Directory]::CreateDirectory($payloadPath)

function Require([bool]$Condition, [string]$Message) {
    if (!$Condition) { throw $Message }
}

function Get-Sha256([string]$Path) {
    $digest = [Security.Cryptography.SHA256]::Create()
    $file = [IO.File]::OpenRead($Path)
    try { return [BitConverter]::ToString($digest.ComputeHash($file)).Replace('-', '') }
    finally { $file.Dispose(); $digest.Dispose() }
}

if ($Phase -eq 'Cleanup') {
    Import-Module BitsTransfer
    $names = @{}
    foreach ($folder in @($queuePath, (Join-Path $TestRoot 'gui/Anything Downloads'))) {
        if (![IO.Directory]::Exists($folder)) { continue }
        foreach ($record in (Get-ChildItem -LiteralPath $folder -Filter '*.json' -File)) {
            if ($record.BaseName -cmatch '^[0-9a-f]{32}$') {
                $names["Anything Downloads v1 $($record.BaseName)"] = $true
            }
        }
    }
    Get-BitsTransfer | Where-Object { $names.ContainsKey($_.DisplayName) } | Remove-BitsTransfer -Confirm:$false
    exit
}

if ($Phase -eq 'Gui') {
    Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes
    # Windows PowerShell's WinForms host exposes native HWNDs without UIA Invoke/Value patterns.
    Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
public static class DownloadTestWindow {
    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    public static extern IntPtr SendMessage(IntPtr handle, uint message, IntPtr wParam, string text);
    [DllImport("user32.dll", SetLastError = true)]
    public static extern bool PostMessage(IntPtr handle, uint message, IntPtr wParam, IntPtr lParam);
}
'@
    $env:LOCALAPPDATA = Join-Path $TestRoot 'gui'
    $gui = Join-Path $client 'AnythingDownloads.ps1'
    $launch = [Diagnostics.ProcessStartInfo]::new((Join-Path $PSHOME 'powershell.exe'),
        ('-NoProfile -STA -File "{0}" -SaveFolder "{1}"' -f $gui, $payloadPath))
    $launch.UseShellExecute = $false
    $launch.CreateNoWindow = $true
    $launch.RedirectStandardError = $true
    $process = [Diagnostics.Process]::Start($launch)
    $stderr = $process.StandardError.ReadToEndAsync()
    $window = $null
    try {
        $desktop = [Windows.Automation.AutomationElement]::RootElement
        $byPid = [Windows.Automation.PropertyCondition]::new([Windows.Automation.AutomationElement]::ProcessIdProperty, $process.Id)
        $byName = [Windows.Automation.PropertyCondition]::new([Windows.Automation.AutomationElement]::NameProperty, 'Anything Downloads')
        $windowQuery = [Windows.Automation.AndCondition]::new($byPid, $byName)
        for ($attempt = 0; $attempt -lt 50; $attempt++) {
            $window = $desktop.FindFirst([Windows.Automation.TreeScope]::Children, $windowQuery)
            if ($window) { break }
            if ($process.HasExited) { break }
            Start-Sleep -Milliseconds 200
        }
        if (!$window -and $stderr.IsCompleted -and $stderr.Result) { throw $stderr.Result }
        Require ($null -ne $window) 'The production WinForms window did not open.'
        $nodes = $window.FindAll([Windows.Automation.TreeScope]::Descendants, [Windows.Automation.Condition]::TrueCondition)
        $edits = @($nodes | Where-Object { $_.Current.ClassName -like 'WindowsForms10.EDIT.*' } |
            Sort-Object { $_.Current.BoundingRectangle.Top })
        $buttons = @{}
        foreach ($button in ($nodes | Where-Object { $_.Current.ClassName -like 'WindowsForms10.BUTTON.*' })) {
            $buttons[$button.Current.Name] = [IntPtr]$button.Current.NativeWindowHandle
        }
        Require ($edits.Count -eq 3) 'The WinForms window omitted the URL, filename, or folder field.'
        foreach ($label in @('Add download', 'Pause', 'Resume', 'Cancel', 'Show in folder')) {
            Require $buttons.ContainsKey($label) "The WinForms window omitted $label."
        }
        $urlHandle = [IntPtr]$edits[0].Current.NativeWindowHandle
        $nameHandle = [IntPtr]$edits[1].Current.NativeWindowHandle
        # WM_SETTEXT and BM_CLICK exercise the created input controls and button.
        Require ([DownloadTestWindow]::SendMessage($urlHandle, 0x000C, [IntPtr]::Zero, "$BaseUrl/quick.bin") -ne [IntPtr]::Zero) 'Could not enter the fixture URL.'
        Require ([DownloadTestWindow]::SendMessage($nameHandle, 0x000C, [IntPtr]::Zero, 'gui.bin') -ne [IntPtr]::Zero) 'Could not enter the filename.'
        Require ([DownloadTestWindow]::PostMessage($buttons['Add download'], 0x00F5, [IntPtr]::Zero, [IntPtr]::Zero)) 'Could not invoke Add download.'
        $result = Join-Path $payloadPath 'gui.bin'
        $deadline = [DateTime]::UtcNow.AddSeconds(25)
        while (![IO.File]::Exists($result) -and [DateTime]::UtcNow -lt $deadline) { Start-Sleep -Milliseconds 200 }
        Require ([IO.File]::Exists($result)) 'Submitting the GUI fields did not publish the download.'
        Require ((Get-Sha256 $result) -eq $ExpectedHash) 'The GUI download bytes differ from the fixture.'
        'PASS production desktop window, native controls, and downloading through the GUI'
    } finally {
        if ($window) {
            try { $null = [DownloadTestWindow]::PostMessage([IntPtr]$window.Current.NativeWindowHandle, 0x0010, [IntPtr]::Zero, [IntPtr]::Zero) } catch {}
        }
        if (!$process.WaitForExit(5000)) { $process.Kill(); $process.WaitForExit() }
    }
    exit
}

Import-Module (Join-Path $client 'DownloadQueue.psm1')
$queue = Open-AnythingQueue $queuePath

function Wait-ForTransfer([string]$Id, [scriptblock]$Condition, [int]$Timeout = 20) {
    $deadline = [DateTime]::UtcNow.AddSeconds($Timeout)
    do {
        $row = Get-AnythingTransfers $queue | Where-Object Id -eq $Id
        if ($row -and (& $Condition $row)) { return $row }
        if ($row -and $row.State -in @('Error', 'Save failed', 'Interrupted')) {
            throw "Unexpected download state $($row.State). $($row.Detail)"
        }
        Start-Sleep -Milliseconds 140
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "Timed out waiting for download $Id. Last state was $($row.State)."
}

try {
    if ($Phase -eq 'Start') {
        $secondQueue = $null
        try { $secondQueue = Open-AnythingQueue $queuePath } catch {}
        if ($secondQueue) { Close-AnythingQueue $secondQueue; throw 'Two processes can publish from the same queue.' }
        foreach ($invalid in @(
            @{ Address = 'file:///C:/Windows/win.ini'; Name = 'ignored' },
            @{ Address = 'https://test:secret@example.com/file'; Name = 'ignored' },
            @{ Address = "$BaseUrl/quick.bin"; Name = '..\escape.bin' },
            @{ Address = "$BaseUrl/quick.bin"; Name = 'NUL.txt' }
        )) {
            $rejected = $false
            try { $null = Add-AnythingTransfer $queue $invalid.Address $payloadPath $invalid.Name } catch { $rejected = $true }
            Require $rejected 'An invalid URL or filename was accepted.'
        }
        Require ($queue.Records.Count -eq 0) 'Invalid input was queued.'
        [IO.File]::WriteAllText((Join-Path $payloadPath 'movie.bin'), 'existing file')
        $id = Add-AnythingTransfer $queue "$BaseUrl/slow.bin?verify=literal" $payloadPath 'movie.bin'
        $active = Wait-ForTransfer $id { param($row) $row.State -eq 'Transferring' -and $row.BytesDone -ge 262144 }
        Require ($active.CanPause -and $active.CanCancel) 'The transfer does not advertise its supported actions.'
        Set-AnythingTransfer $queue $id Pause
        $paused = Wait-ForTransfer $id { param($row) $row.State -eq 'Paused' }
        Require ($paused.BytesDone -ge $active.BytesDone) 'Pausing discarded downloaded progress.'
        Require ($paused.CanResume) 'The paused transfer has no Resume action.'
        Require (![IO.File]::Exists((Join-Path $payloadPath 'movie (1).bin'))) 'The paused file was already published.'
        [IO.File]::WriteAllText((Join-Path $TestRoot 'paused-id.txt'), $id)
        "PASS input validation, queue lock, transfer progress, and pause at $($paused.BytesDone) bytes"
    } else {
        $id = [IO.File]::ReadAllText((Join-Path $TestRoot 'paused-id.txt'))
        $paused = Wait-ForTransfer $id { param($row) $row.State -eq 'Paused' }
        Require ($paused.BytesDone -gt 0 -and $paused.CanResume) 'The new process could not recover the paused download.'
        Set-AnythingTransfer $queue $id Resume
        $complete = Wait-ForTransfer $id { param($row) $row.State -eq 'Complete' }
        Require ($complete.Name -eq 'movie (1).bin') 'A collision did not choose the next available filename.'
        Require ((Get-Sha256 $complete.Path) -eq $ExpectedHash) 'The resumed file differs from its source.'
        Require (([IO.File]::ReadAllText((Join-Path $payloadPath 'movie.bin'))) -eq 'existing file') 'Publishing overwrote a file.'
        Set-AnythingTransfer $queue $id Remove
        Require ((Get-Item -LiteralPath $complete.Path).Length -gt 0) 'Removing a queue entry deleted the completed file.'
        $other = Add-AnythingTransfer $queue "$BaseUrl/slow.bin?cancel=1" $payloadPath 'cancelled.bin'
        $null = Wait-ForTransfer $other { param($row) $row.BytesDone -gt 0 -and $row.CanCancel }
        Set-AnythingTransfer $queue $other Cancel
        $stopped = Wait-ForTransfer $other { param($row) $row.State -eq 'Cancelled' }
        Require ($stopped.CanRemove -and !$stopped.Path) 'The cancelled transfer appears to have been published.'
        Require (![IO.File]::Exists((Join-Path $payloadPath 'cancelled.bin'))) 'Cancel left a published file.'
        Require (!(Get-ChildItem -LiteralPath $payloadPath -Filter '.anything-*.pending')) 'The tests left a staging file.'
        'PASS fresh-process recovery, resume, byte integrity, collision, cancellation, and removing history'
    }
} finally { Close-AnythingQueue $queue }
