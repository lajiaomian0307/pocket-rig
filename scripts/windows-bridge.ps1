# Internal bridge. Arguments supplied by games and pairing travel via env, never -Command.
param([Parameter(Mandatory)][ValidateSet('service-running','hide-tray','shortcut','icon','credential','save-credential','game-status','apply-nvenc','set-display-mode','close-game')][string]$Operation)
$ErrorActionPreference='Stop'
[Console]::OutputEncoding=New-Object System.Text.UTF8Encoding($false)
switch ($Operation) {
    'service-running' {
        $service = Get-Service -Name ApolloService -ErrorAction SilentlyContinue
        [bool]($service -and $service.Status -ne 'Stopped')
    }
    'save-credential' {
        if (![Console]::IsInputRedirected) { throw 'Expected a private input pipe.' }
        try {
            [Console]::InputEncoding=New-Object System.Text.UTF8Encoding($false)
            $inputData=[Console]::In.ReadToEnd() | ConvertFrom-Json
            if (!$inputData.username -or !$inputData.password) { throw 'Invalid credential' }
            $secret=ConvertTo-SecureString $inputData.password -AsPlainText -Force
            $credential=[PSCredential]::new($inputData.username,$secret)
            . "$PSScriptRoot\windows-common.ps1"
            Save-ApolloCredential $credential $env:GC_INPUT_FILE
        } catch { throw 'Credential storage failed.' }
    }
    'shortcut' {
        . "$PSScriptRoot\windows-common.ps1"
        Read-GameShortcut $env:GC_INPUT_FILE | ConvertTo-Json -Compress
    }
    'icon' {
        Add-Type -AssemblyName System.Drawing
        $icon=[System.Drawing.Icon]::ExtractAssociatedIcon($env:GC_INPUT_FILE)
        if (!$icon) { throw 'No icon' }
        $stream=New-Object IO.MemoryStream
        try {
            $bitmap=$icon.ToBitmap()
            $bitmap.Save($stream,[System.Drawing.Imaging.ImageFormat]::Png)
            [Convert]::ToBase64String($stream.ToArray())
        } finally {
            if ($bitmap) { $bitmap.Dispose() }
            $icon.Dispose()
            $stream.Dispose()
        }
    }
    'credential' {
        if (![Console]::IsOutputRedirected) { throw 'Internal operation only.' }
        Add-Type -AssemblyName System.Security
        $encrypted=[IO.File]::ReadAllBytes($env:GC_INPUT_FILE)
        $bytes=[Security.Cryptography.ProtectedData]::Unprotect($encrypted,$null,'CurrentUser')
        try { [Text.Encoding]::UTF8.GetString($bytes) }
        finally { [Array]::Clear($bytes,0,$bytes.Length) }
    }
    { $_ -in 'hide-tray','apply-nvenc','set-display-mode' } {
        $cfgDir = $env:GC_APOLLO_CONFIG_DIR
        if (!$cfgDir -or $cfgDir -notmatch '^[a-zA-Z]:[\\/]' -or $cfgDir -match '[\x00-\x1f"<>|*]') {
            throw 'Invalid Apollo config directory.'
        }
        if ($Operation -eq 'hide-tray') {
            . "$PSScriptRoot\windows-common.ps1"
            Update-ApolloNvencConfig -ConfigDir $cfgDir -TrayOnly | ConvertTo-Json -Compress
            break
        }
        if ($Operation -eq 'set-display-mode') {
            if ($env:GC_DISPLAY_MODE -cnotin 'virtual_only','keep_physical') { throw 'Invalid display mode.' }
            . "$PSScriptRoot\windows-common.ps1"
            Update-ApolloNvencConfig -ConfigDir $cfgDir -DisplayOnly -DisplayMode $env:GC_DISPLAY_MODE | ConvertTo-Json -Compress
            break
        }
        $nv = @(Get-CimInstance Win32_PnPEntity -Filter "PNPClass = 'Display'" -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -match 'NVIDIA' -and $_.Status -eq 'OK' }) | Select-Object -First 1
        if (!$nv) {
            @{ applied=$false; reason='no_nvidia_gpu' } | ConvertTo-Json -Compress
            break
        }
        . "$PSScriptRoot\windows-common.ps1"
        $res = Update-ApolloNvencConfig -ConfigDir ([IO.Path]::GetFullPath($cfgDir)) -AdapterName $nv.Name
        @{ applied=$true; changed=[bool]$res.changed } | ConvertTo-Json -Compress
    }
    { $_ -in 'game-status','close-game' } {
        $exeRaw = $env:GC_GAME_EXE
        $dirRaw = $env:GC_GAME_WORKDIR
        if (!$exeRaw -or !$dirRaw) { throw 'Missing game probe paths.' }
        if ($exeRaw -notmatch '^[a-zA-Z]:[\\/]' -or $dirRaw -notmatch '^[a-zA-Z]:[\\/]' -or
            $exeRaw -match '[\x00-\x1f"<>|*?]' -or $dirRaw -match '[\x00-\x1f"<>|*?]') {
            throw 'Invalid local path.'
        }
        $targetExe = [IO.Path]::GetFullPath($exeRaw)
        $workDir = [IO.Path]::GetFullPath($dirRaw)
        if ($targetExe -notmatch '(?i)\.exe$') { throw 'Expected an .exe target.' }

        $blocked = '^(cmd|powershell|powershell_ise|pwsh|mshta|wscript|cscript|rundll32|regsvr32|explorer|conhost|msiexec|pythonw?|node|bash|wsl)\.exe$'
        if ([IO.Path]::GetFileName($targetExe) -match $blocked -or $targetExe.Substring(2).Contains(':') -or $workDir.Substring(2).Contains(':')) {
            throw 'Unsafe game target.'
        }
        if ($Operation -eq 'close-game' -and (!(Test-Path -LiteralPath $targetExe -PathType Leaf) -or
            !(Test-Path -LiteralPath $workDir -PathType Container) -or $targetExe.StartsWith("$env:windir\", [StringComparison]::OrdinalIgnoreCase))) {
            throw 'Invalid managed game.'
        }
        $probeSource = @'
using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;
using System.Text;

public sealed class GcWin32GameProbe {
    private const uint TH32CS_SNAPPROCESS = 0x00000002;
    private const uint PROCESS_QUERY_LIMITED_INFORMATION = 0x1000;

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct PROCESSENTRY32 {
        public uint dwSize;
        public uint cntUsage;
        public uint th32ProcessID;
        public IntPtr th32DefaultHeapID;
        public uint th32ModuleID;
        public uint cntThreads;
        public uint th32ParentProcessID;
        public int pcPriClassBase;
        public uint dwFlags;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 260)]
        public string szExeFile;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct RECT {
        public int Left;
        public int Top;
        public int Right;
        public int Bottom;
    }

    private delegate bool EnumWindowsProc(IntPtr hWnd, IntPtr lParam);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr CreateToolhelp32Snapshot(uint dwFlags, uint th32ProcessID);

    [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool Process32First(IntPtr hSnapshot, ref PROCESSENTRY32 lppe);

    [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool Process32Next(IntPtr hSnapshot, ref PROCESSENTRY32 lppe);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr OpenProcess(uint dwDesiredAccess, bool bInheritHandle, uint dwProcessId);

    [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool QueryFullProcessImageName(IntPtr hProcess, uint dwFlags, StringBuilder lpExeName, ref int lpdwSize);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool CloseHandle(IntPtr hObject);

    [DllImport("user32.dll")]
    private static extern bool EnumWindows(EnumWindowsProc lpEnumFunc, IntPtr lParam);

    [DllImport("user32.dll")]
    private static extern bool IsWindowVisible(IntPtr hWnd);

    [DllImport("user32.dll")]
    private static extern bool IsIconic(IntPtr hWnd);

    [DllImport("user32.dll")]
    private static extern bool GetWindowRect(IntPtr hWnd, out RECT lpRect);

    [DllImport("user32.dll")]
    private static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint lpdwProcessId);

    private static string GetProcessPath(uint pid) {
        if (pid == 0 || pid == 4) return null;
        IntPtr handle = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid);
        if (handle == IntPtr.Zero) return null;
        try {
            StringBuilder sb = new StringBuilder(1024);
            int cap = sb.Capacity;
            if (QueryFullProcessImageName(handle, 0, sb, ref cap) && cap > 0) {
                return sb.ToString(0, cap);
            }
            return null;
        } finally {
            CloseHandle(handle);
        }
    }

    public readonly Dictionary<uint, long> Managed = new Dictionary<uint, long>();
    private readonly HashSet<uint> visibleCandidates = new HashSet<uint>();

    // A PID alone is never sufficient authority. Accept a previously observed
    // child only if its creation time still matches and it remains in this game directory.
    public static string Instance(uint pid, long created) {
        return pid.ToString("x8") + created.ToString("x16");
    }

    public string[] Observed() {
        var instances = new List<string>();
        foreach (var pair in Managed) instances.Add(Instance(pair.Key, pair.Value));
        return instances.ToArray();
    }

    public GcWin32GameProbe(string targetExe, string workDir, string observed) {
        string workTrim = workDir.TrimEnd('\\', '/');
        string prefix = workTrim + "\\";
        var prior = new HashSet<string>((observed ?? "").Split(','));
        var parents = new Dictionary<uint, uint>();
        var allParents = new Dictionary<uint, uint>();
        var started = new Dictionary<uint, long>();
        IntPtr snap = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
        if (snap == IntPtr.Zero || snap == new IntPtr(-1)) throw new InvalidOperationException("Snapshot unavailable");
        try {
            PROCESSENTRY32 entry = new PROCESSENTRY32();
            entry.dwSize = (uint)Marshal.SizeOf(typeof(PROCESSENTRY32));
            if (!Process32First(snap, ref entry)) throw new InvalidOperationException("Process list unavailable");
            do {
                uint pid = entry.th32ProcessID;
                allParents[pid] = entry.th32ParentProcessID;
                string img = GetProcessPath(pid);
                if (String.IsNullOrEmpty(img)) continue;
                bool root = string.Equals(img, targetExe, StringComparison.OrdinalIgnoreCase);
                bool inside = workTrim.Length > 3 && img.StartsWith(prefix, StringComparison.OrdinalIgnoreCase);
                if (!root && !inside) continue;
                // Directory-only matches are useful for V2 launcher detection, never for closing.
                visibleCandidates.Add(pid);
                try {
                    using (var process = System.Diagnostics.Process.GetProcessById((int)pid)) {
                        long created = process.StartTime.ToFileTimeUtc();
                        started[pid] = created;
                        if (root || prior.Contains(Instance(pid, created))) Managed[pid] = created;
                        else parents[pid] = entry.th32ParentProcessID;
                    }
                } catch (System.ComponentModel.Win32Exception) { }
                  catch (InvalidOperationException) { }
                  catch (ArgumentException) { }
            } while (Process32Next(snap, ref entry));
        } finally {
            CloseHandle(snap);
        }
        bool added;
        do {
            added = false;
            // Preserve V2 window detection for renderers installed outside the working directory.
            foreach (var edge in allParents) {
                if (edge.Value != 0 && visibleCandidates.Contains(edge.Value) && visibleCandidates.Add(edge.Key))
                    added = true;
            }
            foreach (var pair in parents) {
                long parentTime;
                if (!Managed.ContainsKey(pair.Key) && Managed.TryGetValue(pair.Value, out parentTime)
                        && started[pair.Key] >= parentTime) {
                    Managed[pair.Key] = started[pair.Key];
                    added = true;
                }
            }
        } while (added);
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct POINT { public int X, Y; }
    [StructLayout(LayoutKind.Sequential)]
    private struct MONITORINFO { public int size; public RECT monitor, work; public uint flags; }
    [DllImport("user32.dll")] private static extern bool SetProcessDpiAwarenessContext(IntPtr context);
    [DllImport("user32.dll")] private static extern bool SetProcessDPIAware();
    [DllImport("user32.dll")] private static extern bool GetClientRect(IntPtr hwnd, out RECT rect);
    [DllImport("user32.dll")] private static extern bool ClientToScreen(IntPtr hwnd, ref POINT point);
    [DllImport("user32.dll")] private static extern IntPtr MonitorFromWindow(IntPtr hwnd, uint flags);
    [DllImport("user32.dll", ExactSpelling=true)] private static extern bool GetMonitorInfoW(IntPtr monitor, ref MONITORINFO info);
    [DllImport("user32.dll")] private static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] private static extern bool AttachThreadInput(uint idAttach, uint idAttachTo, bool fAttach);
    [DllImport("user32.dll")] private static extern bool BringWindowToTop(IntPtr hWnd);
    [DllImport("user32.dll")] private static extern bool SetForegroundWindow(IntPtr hWnd);
    [DllImport("user32.dll")] private static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);
    [DllImport("kernel32.dll")] private static extern uint GetCurrentThreadId();
    public Dictionary<string,object> WindowRect;
    public IntPtr BestHwnd;
    public void FocusBest() {
        if (BestHwnd == IntPtr.Zero) return;
        uint fgPid; uint fgTid = GetWindowThreadProcessId(GetForegroundWindow(), out fgPid);
        uint curTid = GetCurrentThreadId();
        uint tgtTid = GetWindowThreadProcessId(BestHwnd, out fgPid);
        bool attachedFg = fgTid != 0 && fgTid != curTid && AttachThreadInput(curTid, fgTid, true);
        bool attachedTgt = tgtTid != 0 && tgtTid != curTid && tgtTid != fgTid && AttachThreadInput(curTid, tgtTid, true);
        try {
            if (IsIconic(BestHwnd)) ShowWindow(BestHwnd, 9);
            BringWindowToTop(BestHwnd);
            SetForegroundWindow(BestHwnd);
        } finally {
            if (attachedTgt) AttachThreadInput(curTid, tgtTid, false);
            if (attachedFg) AttachThreadInput(curTid, fgTid, false);
        }
    }
    public bool[] Check(int minWidth, int minHeight) {
        try {
            if (!SetProcessDpiAwarenessContext(new IntPtr(-4))) SetProcessDPIAware();
        } catch (EntryPointNotFoundException) { SetProcessDPIAware(); }
        long largest = 0;
        WindowRect = null;
        BestHwnd = IntPtr.Zero;
        if (visibleCandidates.Count == 0) return new bool[] { false, false };
        bool ready = false;
        EnumWindows(delegate(IntPtr hWnd, IntPtr lParam) {
            uint pid;
            GetWindowThreadProcessId(hWnd, out pid);
            if (!visibleCandidates.Contains(pid)) return true;
            if (!IsWindowVisible(hWnd) || IsIconic(hWnd)) return true;
            RECT rect;
            if (!GetWindowRect(hWnd, out rect)) return true;
            int w = rect.Right - rect.Left;
            int h = rect.Bottom - rect.Top;
            if (w >= minWidth && h >= minHeight) ready = true;
            RECT client;
            POINT origin = new POINT();
            if (!GetClientRect(hWnd, out client) || !ClientToScreen(hWnd, ref origin)) return true;
            int cw = client.Right - client.Left, ch = client.Bottom - client.Top;
            if (cw >= 480 && ch >= 270) ready = true;
            if (cw < 320 || ch < 200 || (long)cw * ch <= largest) return true;
            MONITORINFO info = new MONITORINFO();
            info.size = Marshal.SizeOf(typeof(MONITORINFO));
            if (!GetMonitorInfoW(MonitorFromWindow(hWnd, 2), ref info)) return true;
            int mw = info.monitor.Right - info.monitor.Left, mh = info.monitor.Bottom - info.monitor.Top;
            if (mw <= 0 || mh <= 0) return true;
            double x = origin.X - info.monitor.Left, y = origin.Y - info.monitor.Top;
            double l = Math.Max(0, x / mw), t = Math.Max(0, y / mh);
            double r = Math.Min(1, (x + cw) / mw), b = Math.Min(1, (y + ch) / mh);
            if (r <= l || b <= t) return true;
            largest = (long)cw * ch;
            BestHwnd = hWnd;
            WindowRect = new Dictionary<string,object> {
                {"left",l}, {"top",t}, {"right",r}, {"bottom",b},
                {"clientWidth",cw}, {"clientHeight",ch}, {"monitorWidth",mw}, {"monitorHeight",mh},
                {"fullscreen",l <= .01 && t <= .01 && r >= .99 && b >= .99}
            };
            return true;
        }, IntPtr.Zero);

        return new bool[] { true, ready };
    }
}
'@

        if (!('GcWin32GameProbe' -as [type])) {
            $cacheRoot = if ($env:LOCALAPPDATA) { Join-Path $env:LOCALAPPDATA 'GameConnector\cache' } else { $null }
            $dllPath = if ($cacheRoot) { Join-Path $cacheRoot 'GcWin32GameProbe.v6.1.dll' } else { $null }
            $loaded = $false
            if ($dllPath -and (Test-Path -LiteralPath $dllPath -PathType Leaf)) {
                try { Add-Type -LiteralPath $dllPath; $loaded = [bool]('GcWin32GameProbe' -as [type]) } catch {}
            }
            if (!$loaded) {
                $tmpDll = $null
                if ($dllPath) {
                    try {
                        $null = [IO.Directory]::CreateDirectory($cacheRoot)
                        $tmpDll = "$dllPath.$([guid]::NewGuid()).tmp.dll"
                        Add-Type -TypeDefinition $probeSource -OutputAssembly $tmpDll
                        if (!(Test-Path -LiteralPath $dllPath)) { [IO.File]::Move($tmpDll, $dllPath) }
                        Add-Type -LiteralPath $dllPath
                        $loaded = [bool]('GcWin32GameProbe' -as [type])
                    } catch {} finally {
                        if ($tmpDll -and (Test-Path -LiteralPath $tmpDll)) {
                            Remove-Item -LiteralPath $tmpDll -Force -ErrorAction SilentlyContinue
                        }
                    }
                }
                if (!$loaded) { Add-Type -TypeDefinition $probeSource }
            }
        }

        $probe = [GcWin32GameProbe]::new($targetExe, $workDir, $env:GC_GAME_OBSERVED)
        if ($Operation -eq 'close-game') {
            $targets = @()
            $count = 0
            try {
                foreach ($processId in $probe.Managed.Keys) {
                    try {
                        $proc = [Diagnostics.Process]::GetProcessById($processId)
                        $null = $proc.Handle
                        if ($proc.StartTime.ToFileTimeUtc() -ne $probe.Managed[$processId]) { continue }
                        $image = $proc.MainModule.FileName
                        if (!$image -or [IO.Path]::GetFileName($image) -match $blocked -or
                            $image.StartsWith("$env:windir\", [StringComparison]::OrdinalIgnoreCase)) { continue }
                        if ($image -ne $targetExe -and !$image.StartsWith($workDir.TrimEnd('\') + '\', [StringComparison]::OrdinalIgnoreCase)) { continue }
                        $targets += $proc
                        $null = $proc.CloseMainWindow()
                    } catch { continue }
                }
                $timer = [Diagnostics.Stopwatch]::StartNew()
                foreach ($proc in $targets) {
                    try {
                        if (!$proc.WaitForExit([Math]::Max(0,1200-[int]$timer.ElapsedMilliseconds))) {
                            $proc.Kill()
                            $count++
                        }
                    } catch {}
                }
                $remaining = @($targets | Where-Object { !$_.WaitForExit(100) })
                @{ closed=($targets.Count -gt 0 -and !$remaining.Count); terminatedCount=$count } | ConvertTo-Json -Compress
            } finally {
                foreach ($proc in $targets) { $proc.Dispose() }
            }
            break
        }
        $state = $probe.Check(640, 360)
        if ($env:GC_FOCUS_GAME -eq '1' -and $probe.BestHwnd -ne [IntPtr]::Zero) {
            try { $probe.FocusBest() } catch {}
        }
        @{ running=[bool]$state[0]; windowReady=[bool]$state[1]; windowRect=$probe.WindowRect; observed=$probe.Observed() } | ConvertTo-Json -Compress
    }
}
