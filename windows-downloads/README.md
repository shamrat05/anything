# Anything Downloads for Windows

Queue direct file links, watch progress, pause or resume a transfer, and find the saved file in Explorer. Windows 10 or 11 with Windows PowerShell 5.1 and the built-in Background Intelligent Transfer Service (BITS) is required. No administrator access or installer is needed.

## Run

Open `Anything Downloads.cmd` from this folder, or run the following in PowerShell from the repository root.

```powershell
powershell.exe -NoProfile -STA -File .\windows-downloads\AnythingDownloads.ps1
```

Paste a direct HTTP or HTTPS URL, choose the destination folder, and select **Add download**. Use **Save as** to override the filename from the link. If the destination already contains a file with the same name, Anything adds a number. Select a row for its actions. **Remove entry** removes the queue record and keeps the saved file. **Show in folder** opens Explorer without running the downloaded file.

The queue is kept in your Windows profile. BITS can continue a transfer with the app closed while your Windows session is signed in. Reopen Anything Downloads to publish transfers that finished while the window was closed. Paused jobs stay paused until you select **Resume**.

Use a URL served directly as a file. BITS needs a server that reports the file size and supports byte-range requests. This client handles desktop direct downloads. Android browser capture, adaptive streams, and torrents are separate features. [Microsoft BITS HTTP requirements](https://learn.microsoft.com/en-us/windows/win32/bits/http-requirements-for-bits-downloads)

## Verify on Windows

Run this from the repository root with Python 3 installed. The test uses a loopback server and a temporary queue. Add `--gui` on an interactive Windows desktop to include a window and end-to-end GUI download check.

```powershell
python windows-downloads/tests/test_downloads.py --gui
```
