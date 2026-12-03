param([string]$SaveFolder)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

Add-Type -AssemblyName System.Windows.Forms, System.Drawing
[Windows.Forms.Application]::EnableVisualStyles()

try {
    Import-Module (Join-Path $PSScriptRoot 'DownloadQueue.psm1')
    $queue = Open-AnythingQueue (Join-Path $env:LOCALAPPDATA 'Anything Downloads')
} catch {
    $null = [Windows.Forms.MessageBox]::Show($_.Exception.Message, 'Anything Downloads',
        [Windows.Forms.MessageBoxButtons]::OK, [Windows.Forms.MessageBoxIcon]::Error)
    exit 1
}

$form = [Windows.Forms.Form]::new()
$form.Text = 'Anything Downloads'
$form.StartPosition = 'CenterScreen'
$form.ClientSize = [Drawing.Size]::new(840, 520)
$form.MinimumSize = [Drawing.Size]::new(735, 430)
$form.AutoScaleMode = 'Dpi'
$form.Font = [Drawing.Font]::new('Segoe UI', 10)
$form.BackColor = [Drawing.Color]::FromArgb(248, 250, 252)

$layout = [Windows.Forms.TableLayoutPanel]::new()
$layout.Dock = 'Fill'
$layout.Padding = [Windows.Forms.Padding]::new(16)
$layout.ColumnCount = 3
$layout.RowCount = 7
$null = $layout.ColumnStyles.Add([Windows.Forms.ColumnStyle]::new('AutoSize'))
$null = $layout.ColumnStyles.Add([Windows.Forms.ColumnStyle]::new('Percent', 100))
$null = $layout.ColumnStyles.Add([Windows.Forms.ColumnStyle]::new('AutoSize'))
foreach ($height in @(36, 36, 36, 40)) {
    $null = $layout.RowStyles.Add([Windows.Forms.RowStyle]::new('Absolute', $height))
}
$null = $layout.RowStyles.Add([Windows.Forms.RowStyle]::new('Percent', 100))
$null = $layout.RowStyles.Add([Windows.Forms.RowStyle]::new('Absolute', 24))
$null = $layout.RowStyles.Add([Windows.Forms.RowStyle]::new('Absolute', 47))
$form.Controls.Add($layout)

function Add-Input([string]$Label, [int]$Row) {
    $caption = [Windows.Forms.Label]::new()
    $caption.Text = $Label
    $caption.AutoSize = $true
    $caption.Anchor = 'Left'
    $layout.Controls.Add($caption, 0, $Row)
    $field = [Windows.Forms.TextBox]::new()
    $field.AccessibleName = $Label
    $field.Dock = 'Fill'
    $layout.Controls.Add($field, 1, $Row)
    return $field
}

function New-Button([string]$Label) {
    $button = [Windows.Forms.Button]::new()
    $button.Text = $Label
    $button.AutoSize = $true
    $button.AutoSizeMode = 'GrowAndShrink'
    $button.Padding = [Windows.Forms.Padding]::new(7, 0, 7, 0)
    $button.MinimumSize = [Drawing.Size]::new(84, 30)
    return $button
}

$address = Add-Input 'Download URL' 0
$name = Add-Input 'Save as (optional)' 1
$folder = Add-Input 'Save folder' 2
$folder.ReadOnly = $true
$downloadsFolder = [Microsoft.Win32.Registry]::GetValue(
    'HKEY_CURRENT_USER\Software\Microsoft\Windows\CurrentVersion\Explorer\User Shell Folders',
    '{374DE290-123F-4565-9164-39C4925E467B}', (Join-Path $env:USERPROFILE 'Downloads'))
$folder.Text = [Environment]::ExpandEnvironmentVariables($downloadsFolder)
if (-not [IO.Directory]::Exists($folder.Text)) { $folder.Text = $env:USERPROFILE }
if ($SaveFolder -and [IO.Directory]::Exists($SaveFolder)) {
    $folder.Text = [IO.Path]::GetFullPath($SaveFolder)
}
$browse = New-Button 'Browse...'
$layout.Controls.Add($browse, 2, 2)

$toolbar = [Windows.Forms.FlowLayoutPanel]::new()
$toolbar.Dock = 'Fill'
$toolbar.WrapContents = $false
$layout.Controls.Add($toolbar, 0, 3)
$layout.SetColumnSpan($toolbar, 3)
$add = New-Button 'Add download'
$add.FlatStyle = 'Flat'
$add.BackColor = [Drawing.Color]::FromArgb(30, 64, 175)
$add.ForeColor = [Drawing.Color]::White
$toolbar.Controls.Add($add)
$form.AcceptButton = $add

$list = [Windows.Forms.ListView]::new()
$list.AccessibleName = 'Download queue'
$list.View = 'Details'
$list.FullRowSelect = $true
$list.MultiSelect = $false
$list.HideSelection = $false
$list.Dock = 'Fill'
$null = $list.Columns.Add('File', 300)
$null = $list.Columns.Add('Status', 145)
$null = $list.Columns.Add('Progress', 105)
$null = $list.Columns.Add('Transferred', 160)
$layout.Controls.Add($list, 0, 4)
$layout.SetColumnSpan($list, 3)

$progress = [Windows.Forms.ProgressBar]::new()
$progress.AccessibleName = 'Selected download progress'
$progress.Dock = 'Fill'
$layout.Controls.Add($progress, 0, 5)
$layout.SetColumnSpan($progress, 3)

$footer = [Windows.Forms.TableLayoutPanel]::new()
$footer.Dock = 'Fill'
$footer.ColumnCount = 2
$null = $footer.ColumnStyles.Add([Windows.Forms.ColumnStyle]::new('AutoSize'))
$null = $footer.ColumnStyles.Add([Windows.Forms.ColumnStyle]::new('Percent', 100))
$layout.Controls.Add($footer, 0, 6)
$layout.SetColumnSpan($footer, 3)
$actions = [Windows.Forms.FlowLayoutPanel]::new()
$actions.AutoSize = $true
$actions.WrapContents = $false
$footer.Controls.Add($actions, 0, 0)
$pause = New-Button 'Pause'
$resume = New-Button 'Resume'
$cancel = New-Button 'Cancel'
$remove = New-Button 'Remove entry'
$locate = New-Button 'Show in folder'
$actions.Controls.AddRange(@($pause, $resume, $cancel, $remove, $locate))
$status = [Windows.Forms.Label]::new()
$status.Dock = 'Fill'
$status.TextAlign = 'MiddleLeft'
$status.AutoEllipsis = $true
$footer.Controls.Add($status, 1, 0)

function Format-Size([double]$Size) {
    if ($Size -lt 1KB) { return '{0:N0} B' -f $Size }
    if ($Size -lt 1MB) { return '{0:N1} KiB' -f ($Size / 1KB) }
    if ($Size -lt 1GB) { return '{0:N1} MiB' -f ($Size / 1MB) }
    return '{0:N1} GiB' -f ($Size / 1GB)
}

function Get-SelectedTransfer {
    if ($list.SelectedItems.Count) { return $list.SelectedItems[0].Tag }
}

function Get-Percent($Transfer) {
    if ($Transfer.State -eq 'Complete') { return 100 }
    if (!$Transfer.BytesTotal -or $Transfer.BytesTotal -eq [UInt64]::MaxValue) { return 0 }
    return [int][Math]::Min(100, [Math]::Floor(100.0 * $Transfer.BytesDone / $Transfer.BytesTotal))
}

function Update-Selection {
    $selected = Get-SelectedTransfer
    $pause.Enabled = $selected -and $selected.CanPause
    $resume.Enabled = $selected -and $selected.CanResume
    $cancel.Enabled = $selected -and $selected.CanCancel
    $remove.Enabled = $selected -and $selected.CanRemove
    $locate.Enabled = $selected -and [IO.Directory]::Exists($selected.Folder)
    $progress.Value = if ($selected) { Get-Percent $selected } else { 0 }
    $status.Text = if ($selected -and $selected.Detail) { $selected.Detail }
                   elseif ($queue.Skipped) { "Skipped $($queue.Skipped) invalid queue entries." }
                   else { '' }
}

function Refresh-Queue {
    $selected = Get-SelectedTransfer
    $transfers = @(Get-AnythingTransfers $queue)
    $list.BeginUpdate()
    try {
        $byId = @{}
        foreach ($item in $list.Items) { $byId[$item.Tag.Id] = $item }
        $activeIds = @{}
        foreach ($transfer in $transfers) {
            $activeIds[$transfer.Id] = $true
            $item = $byId[$transfer.Id]
            if (!$item) {
                $item = [Windows.Forms.ListViewItem]::new()
                $null = $item.SubItems.Add('')
                $null = $item.SubItems.Add('')
                $null = $item.SubItems.Add('')
                $item.Tag = $transfer
                $null = $list.Items.Insert(0, $item)
            }
            $item.Tag = $transfer
            $item.Text = $transfer.Name
            $item.SubItems[1].Text = $transfer.State
            $item.SubItems[2].Text = '{0}%' -f (Get-Percent $transfer)
            $item.SubItems[3].Text = Format-Size $transfer.BytesDone
            if ($selected -and $selected.Id -eq $transfer.Id) { $item.Selected = $true }
        }
        for ($i = $list.Items.Count - 1; $i -ge 0; $i--) {
            if (-not $activeIds.ContainsKey($list.Items[$i].Tag.Id)) { $list.Items.RemoveAt($i) }
        }
    } finally { $list.EndUpdate() }
    Update-Selection
}

function Show-DownloadError([string]$Message) {
    $null = [Windows.Forms.MessageBox]::Show($form, $Message, $form.Text,
        [Windows.Forms.MessageBoxButtons]::OK, [Windows.Forms.MessageBoxIcon]::Warning)
}

function Invoke-TransferAction([string]$Action) {
    $selected = Get-SelectedTransfer
    if (!$selected) { return }
    if ($Action -eq 'Cancel') {
        $answer = [Windows.Forms.MessageBox]::Show($form,
            "Cancel the download of $($selected.Name)?", $form.Text,
            [Windows.Forms.MessageBoxButtons]::YesNo, [Windows.Forms.MessageBoxIcon]::Question)
        if ($answer -ne 'Yes') { return }
    }
    try {
        Set-AnythingTransfer $queue $selected.Id $Action
        Refresh-Queue
    } catch { Show-DownloadError $_.Exception.Message }
}

$list.Add_SelectedIndexChanged({ Update-Selection })
$browse.Add_Click({
    $picker = [Windows.Forms.FolderBrowserDialog]::new()
    try {
        $picker.SelectedPath = $folder.Text
        if ($picker.ShowDialog($form) -eq 'OK') { $folder.Text = $picker.SelectedPath }
    } finally { $picker.Dispose() }
})
$add.Add_Click({
    try {
        $id = Add-AnythingTransfer $queue $address.Text $folder.Text $name.Text
        $address.Clear()
        $name.Clear()
        Refresh-Queue
        foreach ($item in $list.Items) {
            if ($item.Tag.Id -eq $id) { $item.Selected = $true; $item.EnsureVisible(); break }
        }
    } catch { Show-DownloadError $_.Exception.Message }
})
$pause.Add_Click({ Invoke-TransferAction 'Pause' })
$resume.Add_Click({ Invoke-TransferAction 'Resume' })
$cancel.Add_Click({ Invoke-TransferAction 'Cancel' })
$remove.Add_Click({ Invoke-TransferAction 'Remove' })
$locate.Add_Click({
    $selected = Get-SelectedTransfer
    if (!$selected) { return }
    try {
        $argument = if ($selected.Path) { '/select,"' + $selected.Path + '"' }
                    else { '"' + $selected.Folder + '"' }
        Start-Process -FilePath explorer.exe -ArgumentList $argument
    } catch { Show-DownloadError $_.Exception.Message }
})

$timer = [Windows.Forms.Timer]::new()
$timer.Interval = 1000
$timer.Add_Tick({
    try { Refresh-Queue } catch { $status.Text = $_.Exception.Message }
})
try {
    Update-Selection
    $form.Add_Shown({
        try { Refresh-Queue } catch { $status.Text = $_.Exception.Message }
        $timer.Start()
        $address.Select()
    })
    [Windows.Forms.Application]::Run($form)
} finally {
    $timer.Dispose()
    $form.Dispose()
    Close-AnythingQueue $queue
}
