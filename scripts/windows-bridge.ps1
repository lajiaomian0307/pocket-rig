# Internal bridge. Arguments supplied by games and pairing travel via env, never -Command.
param([Parameter(Mandatory)][ValidateSet('service-running','is-elevated','hide-tray','shortcut','scan-shortcuts','icon','credential','save-credential','game-status','focus-game','apply-nvenc','set-display-mode','set-encoding-profile','set-network-mode','close-game','display-topology','ensure-extended-display','restore-physical-primary','restore-single-physical','relocate-game-to-virtual')][string]$Operation)
$ErrorActionPreference='Stop'
[Console]::OutputEncoding=New-Object System.Text.UTF8Encoding($false)
function Import-DisplayBridge {
    if ('GcDisplay' -as [type]) { return }
    $source = Join-Path $PSScriptRoot 'windows-display.cs'
    if ($env:LOCALAPPDATA) {
        $cacheRoot = Join-Path $env:LOCALAPPDATA 'GameConnector\cache'
        # Bump the DLL version whenever windows-display.cs changes.
        $dllPath = Join-Path $cacheRoot 'GcDisplay.v9.dll'
        $tmpDll = $null
        try {
            if (!(Test-Path -LiteralPath $dllPath -PathType Leaf)) {
                $null = [IO.Directory]::CreateDirectory($cacheRoot)
                $tmpDll = "$dllPath.$([guid]::NewGuid()).tmp.dll"
                Add-Type -TypeDefinition ([IO.File]::ReadAllText($source)) -OutputAssembly $tmpDll
                try { [IO.File]::Move($tmpDll, $dllPath) }
                catch [IO.IOException] {
                    # A concurrent probe may already have published its complete DLL.
                    if (!(Test-Path -LiteralPath $dllPath -PathType Leaf)) { throw }
                }
            }
            Add-Type -LiteralPath $dllPath
        } catch {
            # An unavailable or unreadable cache must not block the in-memory probe.
        } finally {
            if ($tmpDll -and (Test-Path -LiteralPath $tmpDll)) {
                Remove-Item -LiteralPath $tmpDll -Force -ErrorAction SilentlyContinue
            }
        }
    }
    if (!('GcDisplay' -as [type])) { Add-Type -Path $source }
}
switch ($Operation) {
    'display-topology' {
        Import-DisplayBridge
        [GcDisplay]::Read() | ConvertTo-Json -Depth 4 -Compress
    }
    'ensure-extended-display' {
        foreach ($value in $env:GC_TARGET_WIDTH,$env:GC_TARGET_HEIGHT,$env:GC_TARGET_FPS) {
            if (!$value -or $value -cnotmatch '\A[1-9][0-9]{1,3}\z') { throw 'Invalid display target.' }
        }
        if ($null -ne $env:GC_MAKE_VIRTUAL_PRIMARY -and $env:GC_MAKE_VIRTUAL_PRIMARY -cnotin '0','1') {
            throw 'Invalid primary flag.'
        }
        Import-DisplayBridge
        [GcDisplay]::Ensure([int]$env:GC_TARGET_WIDTH, [int]$env:GC_TARGET_HEIGHT,
            [int]$env:GC_TARGET_FPS, ($env:GC_MAKE_VIRTUAL_PRIMARY -ne '0')) | ConvertTo-Json -Depth 4 -Compress
    }
    'restore-physical-primary' {
        Import-DisplayBridge
        [GcDisplay]::Restore() | ConvertTo-Json -Depth 4 -Compress
    }
    'restore-single-physical' {
        Import-DisplayBridge
        [GcDisplay]::RestoreSinglePhysical() | ConvertTo-Json -Depth 4 -Compress
    }
    'scan-shortcuts' {
        [Console]::InputEncoding=New-Object System.Text.UTF8Encoding($false)
        $paths = [Console]::In.ReadToEnd() | ConvertFrom-Json
        if ($paths.Count -gt 200) { throw 'Too many shortcuts.' }
        $shell = New-Object -ComObject WScript.Shell
        $found = @(foreach ($path in $paths) {
            if ($path -isnot [string] -or $path -notmatch '^[a-z]:[\\/].+\.lnk$' -or $path.Substring(2) -match '[:\x00-\x1f]') { continue }
            try {
                if (!(Test-Path -LiteralPath $path -PathType Leaf)) { continue }
                $link = $shell.CreateShortcut($path)
                @{ path=$path; executable=$link.TargetPath; workingDir=$link.WorkingDirectory }
            } catch { }
        })
        ConvertTo-Json -InputObject $found -Compress
    }
    'service-running' {
        $service = Get-Service -Name ApolloService -ErrorAction SilentlyContinue
        [bool]($service -and $service.Status -ne 'Stopped')
    }
    'is-elevated' {
        $principal = [Security.Principal.WindowsPrincipal]::new([Security.Principal.WindowsIdentity]::GetCurrent())
        [bool]$principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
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
    { $_ -in 'hide-tray','apply-nvenc','set-display-mode','set-encoding-profile','set-network-mode' } {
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
        if ($Operation -eq 'set-encoding-profile') {
            if ($env:GC_ENCODING_PROFILE -cnotin 'ultra_low_latency','balanced_2k144','cinema_hq','wan_stable') { throw 'Invalid encoding profile.' }
            . "$PSScriptRoot\windows-common.ps1"
            Update-ApolloNvencConfig -ConfigDir ([IO.Path]::GetFullPath($cfgDir)) -EncodingProfile $env:GC_ENCODING_PROFILE | ConvertTo-Json -Compress
            break
        }
        if ($Operation -eq 'set-network-mode') {
            $network = @{}
            if ($env:GC_ADDRESS_FAMILY) {
                if ($env:GC_ADDRESS_FAMILY -cnotin 'ipv4','both') { throw 'Invalid address family.' }
                $network.AddressFamily = $env:GC_ADDRESS_FAMILY
            }
            if ($env:GC_UPNP) {
                if ($env:GC_UPNP -cnotin 'enabled','disabled') { throw 'Invalid UPnP setting.' }
                $network.Upnp = $env:GC_UPNP
            }
            if (!$network.Count) { throw 'Missing network settings.' }
            . "$PSScriptRoot\windows-common.ps1"
            Update-ApolloNvencConfig -ConfigDir ([IO.Path]::GetFullPath($cfgDir)) @network | ConvertTo-Json -Compress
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
    { $_ -in 'game-status','focus-game','close-game','relocate-game-to-virtual' } {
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
    private readonly Dictionary<uint, int> candidateTier = new Dictionary<uint, int>();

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

    private static int ClassifyExeTier(string img, string targetExe) {
        if (String.IsNullOrEmpty(img)) return 1;
        string name = System.IO.Path.GetFileName(img) ?? "";
        string lower = name.ToLowerInvariant();
        if (lower.Contains("crashpad") || lower.Contains("crashhandler") || lower.Contains("unitycrash")
                || lower.EndsWith("helper.exe") || lower.Contains("cefprocess")) {
            return 0;
        }
        bool isRoot = string.Equals(img, targetExe, StringComparison.OrdinalIgnoreCase);
        if (lower.Contains("launcher")) {
            return 1;
        }
        return isRoot ? 2 : 3;
    }

    public GcWin32GameProbe(string targetExe, string workDir, string observed) {
        string workTrim = workDir.TrimEnd('\\', '/');
        string prefix = workTrim + "\\";
        var prior = new HashSet<string>((observed ?? "").Split(','));
        var parents = new Dictionary<uint, uint>();
        var allParents = new Dictionary<uint, uint>();
        var allPaths = new Dictionary<uint, string>();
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
                allPaths[pid] = img;
                bool root = string.Equals(img, targetExe, StringComparison.OrdinalIgnoreCase);
                bool inside = workTrim.Length > 3 && img.StartsWith(prefix, StringComparison.OrdinalIgnoreCase);
                if (!root && !inside) continue;
                // Directory-only matches are useful for V2 launcher detection, never for closing.
                visibleCandidates.Add(pid);
                candidateTier[pid] = ClassifyExeTier(img, targetExe);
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
                if (edge.Value != 0 && visibleCandidates.Contains(edge.Value) && visibleCandidates.Add(edge.Key)) {
                    string childPath;
                    allPaths.TryGetValue(edge.Key, out childPath);
                    candidateTier[edge.Key] = ClassifyExeTier(childPath, targetExe);
                    added = true;
                }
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
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct MONITORINFOEXW {
        public int size;
        public RECT monitor;
        public RECT work;
        public uint flags;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)]
        public string szDevice;
    }
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct DISPLAY_DEVICEW {
        public int cb;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)]
        public string DeviceName;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)]
        public string DeviceString;
        public uint StateFlags;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)]
        public string DeviceID;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)]
        public string DeviceKey;
    }

    private delegate bool MonitorEnumProc(IntPtr hMonitor, IntPtr hdcMonitor, ref RECT lprcMonitor, IntPtr dwData);

    [DllImport("user32.dll")] private static extern bool SetProcessDpiAwarenessContext(IntPtr context);
    [DllImport("user32.dll")] private static extern bool SetProcessDPIAware();
    [DllImport("user32.dll")] private static extern bool GetClientRect(IntPtr hwnd, out RECT rect);
    [DllImport("user32.dll")] private static extern bool ClientToScreen(IntPtr hwnd, ref POINT point);
    [DllImport("user32.dll")] private static extern IntPtr MonitorFromWindow(IntPtr hwnd, uint flags);
    [DllImport("user32.dll", ExactSpelling=true)] private static extern bool GetMonitorInfoW(IntPtr monitor, ref MONITORINFO info);
    [DllImport("user32.dll", EntryPoint="GetMonitorInfoW", CharSet=CharSet.Unicode, ExactSpelling=true)]
    private static extern bool GetMonitorInfoExW(IntPtr monitor, ref MONITORINFOEXW info);
    [DllImport("user32.dll")] private static extern bool EnumDisplayMonitors(IntPtr hdc, IntPtr lprcClip, MonitorEnumProc lpfnEnum, IntPtr dwData);
    [DllImport("user32.dll", CharSet=CharSet.Unicode, ExactSpelling=true)]
    private static extern bool EnumDisplayDevicesW(string lpDevice, uint iDevNum, ref DISPLAY_DEVICEW lpDisplayDevice, uint dwFlags);
    [DllImport("user32.dll")] private static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] private static extern IntPtr GetWindow(IntPtr hWnd, uint uCmd);
    [DllImport("user32.dll", CharSet=CharSet.Unicode, ExactSpelling=true)]
    private static extern int GetWindowLongW(IntPtr hWnd, int nIndex);
    [DllImport("user32.dll")] private static extern bool GetLayeredWindowAttributes(IntPtr hwnd, out uint pcrKey, out byte pbAlpha, out uint pdwFlags);
    [DllImport("user32.dll")] private static extern bool SetWindowPos(IntPtr hWnd, IntPtr hWndInsertAfter, int X, int Y, int cx, int cy, uint uFlags);
    [DllImport("user32.dll")] private static extern bool AttachThreadInput(uint idAttach, uint idAttachTo, bool fAttach);
    [DllImport("user32.dll")] private static extern bool BringWindowToTop(IntPtr hWnd);
    [DllImport("user32.dll")] private static extern bool SetForegroundWindow(IntPtr hWnd);
    [DllImport("user32.dll")] private static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);
    [DllImport("user32.dll")] private static extern void SwitchToThisWindow(IntPtr hWnd, bool fAltTab);
    [DllImport("user32.dll")] private static extern void keybd_event(byte bVk, byte bScan, uint dwFlags, UIntPtr dwExtraInfo);
    [DllImport("kernel32.dll")] private static extern uint GetCurrentThreadId();
    [DllImport("dwmapi.dll")] private static extern int DwmGetWindowAttribute(IntPtr hwnd, int dwAttribute, out int pvAttribute, int cbAttribute);
    [DllImport("dwmapi.dll", EntryPoint="DwmGetWindowAttribute")]
    private static extern int DwmGetWindowRect(IntPtr hwnd, int dwAttribute, out RECT pvAttribute, int cbAttribute);

    private const int GWL_STYLE = -16;
    private const int GWL_EXSTYLE = -20;
    private const int WS_CAPTION = 0x00C00000;
    private const int WS_EX_TRANSPARENT = 0x00000020;
    private const int WS_EX_TOOLWINDOW = 0x00000080;
    private const int WS_EX_LAYERED = 0x00080000;
    private const uint LWA_ALPHA = 0x00000002;
    private const uint GW_HWNDPREV = 3;
    private const int DWMWA_EXTENDED_FRAME_BOUNDS = 9;
    private const int DWMWA_CLOAKED = 14;
    private const uint SWP_NOSIZE = 0x0001;
    private const uint SWP_NOMOVE = 0x0002;
    private const uint SWP_NOZORDER = 0x0004;
    private const uint SWP_SHOWWINDOW = 0x0040;
    private const byte VK_MENU = 0x12;
    private const uint KEYEVENTF_KEYUP = 0x0002;

    public Dictionary<string,object> WindowRect;
    public IntPtr BestHwnd;
    public IntPtr IconicHwnd;
    public bool ForegroundMatch;
    public bool Occluded;
    public bool GameOnVirtualDisplay {
        get {
            return BestHwnd != IntPtr.Zero && virtualMonitorHandle != IntPtr.Zero
                && MonitorFromWindow(BestHwnd, 2) == virtualMonitorHandle;
        }
    }
    public bool VirtualDisplayActive;
    private IntPtr virtualMonitorHandle;
    private RECT virtualMonitorRect;
    private RECT virtualWorkRect;

    private static bool IsCloaked(IntPtr hWnd) {
        try {
            int cloaked = 0;
            return DwmGetWindowAttribute(hWnd, DWMWA_CLOAKED, out cloaked, 4) == 0 && cloaked != 0;
        } catch {
            return false;
        }
    }

    private static bool IsZeroOpacityLayered(IntPtr hWnd, int exStyle) {
        if ((exStyle & WS_EX_LAYERED) == 0) return false;
        uint crKey;
        byte alpha;
        uint flags;
        if (GetLayeredWindowAttributes(hWnd, out crKey, out alpha, out flags)) {
            if ((flags & LWA_ALPHA) != 0 && alpha < 16) return true;
        }
        return false;
    }

    private static bool HasVirtualDisplayMarker(string value) {
        if (String.IsNullOrEmpty(value)) return false;
        string upper = value.ToUpperInvariant();
        return upper.Contains("SUDOMAKER") || upper.Contains("SUDOVDA")
            || upper.Contains("MONITOR\\SMK") || upper.Contains("#SMK")
            || upper.Contains("VIRTUAL DISPLAY") || upper.Contains("IDDSAMPLEDRIVER")
            || upper.Contains("MTTVDD");
    }

    private static bool IsVirtualDisplayName(string deviceName) {
        if (String.IsNullOrEmpty(deviceName)) return false;
        uint idx = 0;
        DISPLAY_DEVICEW adapter = new DISPLAY_DEVICEW();
        adapter.cb = Marshal.SizeOf(typeof(DISPLAY_DEVICEW));
        while (EnumDisplayDevicesW(null, idx++, ref adapter, 0)) {
            if (string.Equals(adapter.DeviceName, deviceName, StringComparison.OrdinalIgnoreCase)) {
                if (HasVirtualDisplayMarker(adapter.DeviceString) || HasVirtualDisplayMarker(adapter.DeviceID)) {
                    return true;
                }
                break;
            }
            adapter = new DISPLAY_DEVICEW();
            adapter.cb = Marshal.SizeOf(typeof(DISPLAY_DEVICEW));
        }
        for (uint m = 0; m < 8; m++) {
            DISPLAY_DEVICEW mon = new DISPLAY_DEVICEW();
            mon.cb = Marshal.SizeOf(typeof(DISPLAY_DEVICEW));
            if (!EnumDisplayDevicesW(deviceName, m, ref mon, 0)) break;
            if (HasVirtualDisplayMarker(mon.DeviceString) || HasVirtualDisplayMarker(mon.DeviceID)) return true;
            DISPLAY_DEVICEW monIf = new DISPLAY_DEVICEW();
            monIf.cb = Marshal.SizeOf(typeof(DISPLAY_DEVICEW));
            if (EnumDisplayDevicesW(deviceName, m, ref monIf, 1)) {
                if (HasVirtualDisplayMarker(monIf.DeviceString) || HasVirtualDisplayMarker(monIf.DeviceID)) return true;
            }
        }
        return false;
    }

    private void DetectVirtualDisplay() {
        VirtualDisplayActive = false;
        virtualMonitorHandle = IntPtr.Zero;
        virtualMonitorRect = new RECT();
        virtualWorkRect = new RECT();
        string testRect = Environment.GetEnvironmentVariable("GC_TEST_VIRTUAL_MONITOR_RECT");
        if (!String.IsNullOrEmpty(testRect)) {
            string[] parts = testRect.Split(',');
            int l, t, r, b;
            if (parts.Length == 4 && int.TryParse(parts[0], out l) && int.TryParse(parts[1], out t)
                    && int.TryParse(parts[2], out r) && int.TryParse(parts[3], out b) && r > l && b > t) {
                VirtualDisplayActive = true;
                virtualMonitorHandle = new IntPtr(-999);
                virtualMonitorRect = new RECT { Left = l, Top = t, Right = r, Bottom = b };
                virtualWorkRect = virtualMonitorRect;
                return;
            }
        }
        EnumDisplayMonitors(IntPtr.Zero, IntPtr.Zero, delegate(IntPtr hMon, IntPtr hdc, ref RECT clip, IntPtr data) {
            MONITORINFOEXW info = new MONITORINFOEXW();
            info.size = Marshal.SizeOf(typeof(MONITORINFOEXW));
            if (GetMonitorInfoExW(hMon, ref info) && IsVirtualDisplayName(info.szDevice)) {
                VirtualDisplayActive = true;
                virtualMonitorHandle = hMon;
                virtualMonitorRect = info.monitor;
                virtualWorkRect = info.work;
                return false;
            }
            return true;
        }, IntPtr.Zero);
    }

    private static long ComputeUnionArea(List<RECT> rects) {
        if (rects == null || rects.Count == 0) return 0;
        var xsList = new List<int>(rects.Count * 2);
        for (int i = 0; i < rects.Count; i++) {
            xsList.Add(rects[i].Left);
            xsList.Add(rects[i].Right);
        }
        xsList.Sort();
        long area = 0;
        for (int i = 0; i < xsList.Count - 1; i++) {
            int x0 = xsList[i];
            int x1 = xsList[i + 1];
            if (x1 <= x0) continue;
            var ys = new List<POINT>();
            for (int j = 0; j < rects.Count; j++) {
                RECT r = rects[j];
                if (r.Left <= x0 && r.Right >= x1 && r.Bottom > r.Top) {
                    ys.Add(new POINT { X = r.Top, Y = r.Bottom });
                }
            }
            if (ys.Count == 0) continue;
            ys.Sort(delegate(POINT a, POINT b) {
                int cmp = a.X.CompareTo(b.X);
                return cmp != 0 ? cmp : a.Y.CompareTo(b.Y);
            });
            int curTop = ys[0].X;
            int curBot = ys[0].Y;
            long coveredY = 0;
            for (int k = 1; k < ys.Count; k++) {
                if (ys[k].X <= curBot) {
                    if (ys[k].Y > curBot) curBot = ys[k].Y;
                } else {
                    coveredY += (curBot - curTop);
                    curTop = ys[k].X;
                    curBot = ys[k].Y;
                }
            }
            coveredY += (curBot - curTop);
            area += (long)(x1 - x0) * coveredY;
        }
        return area;
    }

    private void EvaluateOcclusion(RECT bestClientScreen) {
        IntPtr fg = GetForegroundWindow();
        uint fgPid = 0;
        if (fg != IntPtr.Zero) GetWindowThreadProcessId(fg, out fgPid);
        ForegroundMatch = (fg != IntPtr.Zero) && (fg == BestHwnd || visibleCandidates.Contains(fgPid));

        int cw = bestClientScreen.Right - bestClientScreen.Left;
        int ch = bestClientScreen.Bottom - bestClientScreen.Top;
        long totalArea = (long)cw * (long)ch;
        if (totalArea <= 0 || BestHwnd == IntPtr.Zero) {
            Occluded = false;
            return;
        }

        var occluding = new List<RECT>();
        IntPtr cur = GetWindow(BestHwnd, GW_HWNDPREV);
        int guard = 0;
        while (cur != IntPtr.Zero && guard++ < 512) {
            IntPtr next = GetWindow(cur, GW_HWNDPREV);
            if (IsWindowVisible(cur) && !IsIconic(cur) && !IsCloaked(cur)) {
                int exStyle = GetWindowLongW(cur, GWL_EXSTYLE);
                if ((exStyle & WS_EX_TRANSPARENT) == 0 && !IsZeroOpacityLayered(cur, exStyle)) {
                    uint pid = 0;
                    GetWindowThreadProcessId(cur, out pid);
                    if (!visibleCandidates.Contains(pid)) {
                        RECT r;
                        bool hasRect = false;
                        try {
                            hasRect = DwmGetWindowRect(cur, DWMWA_EXTENDED_FRAME_BOUNDS, out r, Marshal.SizeOf(typeof(RECT))) == 0;
                        } catch {
                            r = new RECT();
                        }
                        if (!hasRect) hasRect = GetWindowRect(cur, out r);
                        if (hasRect) {
                            int il = Math.Max(bestClientScreen.Left, r.Left);
                            int it = Math.Max(bestClientScreen.Top, r.Top);
                            int ir = Math.Min(bestClientScreen.Right, r.Right);
                            int ib = Math.Min(bestClientScreen.Bottom, r.Bottom);
                            if (ir > il && ib > it) {
                                occluding.Add(new RECT { Left = il, Top = it, Right = ir, Bottom = ib });
                            }
                        }
                    }
                }
            }
            cur = next;
        }

        long unionArea = ComputeUnionArea(occluding);
        Occluded = ((double)unionArea / (double)totalArea) >= 0.15;
    }

    public Dictionary<string, object> FocusBest() {
        bool movedToVirtual = false;
        IntPtr target = BestHwnd != IntPtr.Zero ? BestHwnd : IconicHwnd;
        if (target == IntPtr.Zero) {
            return new Dictionary<string, object> {
                {"focused", false}, {"movedToVirtualDisplay", false}
            };
        }

        if (IsIconic(target)) {
            ShowWindow(target, 9);
            System.Threading.Thread.Sleep(35);
            Check(640, 360);
            if (BestHwnd != IntPtr.Zero) target = BestHwnd;
        }

        if (VirtualDisplayActive && virtualMonitorHandle != IntPtr.Zero) {
            IntPtr currentMon = MonitorFromWindow(target, 2);
            if (currentMon != virtualMonitorHandle) {
                RECT winRect;
                if (GetWindowRect(target, out winRect)) {
                    int winW = Math.Max(320, winRect.Right - winRect.Left);
                    int winH = Math.Max(200, winRect.Bottom - winRect.Top);
                    int style = GetWindowLongW(target, GWL_STYLE);
                    bool borderless = (style & WS_CAPTION) == 0;
                    RECT dest = borderless ? virtualMonitorRect : virtualWorkRect;
                    int destW = dest.Right - dest.Left;
                    int destH = dest.Bottom - dest.Top;
                    if (destW > 0 && destH > 0) {
                        int newW = borderless ? destW : Math.Min(winW, destW);
                        int newH = borderless ? destH : Math.Min(winH, destH);
                        int newX = dest.Left + (destW - newW) / 2;
                        int newY = dest.Top + (destH - newH) / 2;
                        if (SetWindowPos(target, IntPtr.Zero, newX, newY, newW, newH, SWP_NOZORDER | SWP_SHOWWINDOW)) {
                            movedToVirtual = true;
                        }
                    }
                }
            }
        }

        SetWindowPos(target, new IntPtr(-1), 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_SHOWWINDOW);
        SetWindowPos(target, new IntPtr(-2), 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_SHOWWINDOW);

        uint fgPid;
        uint fgTid = GetWindowThreadProcessId(GetForegroundWindow(), out fgPid);
        uint curTid = GetCurrentThreadId();
        uint tgtTid = GetWindowThreadProcessId(target, out fgPid);
        bool attachedFg = fgTid != 0 && fgTid != curTid && AttachThreadInput(curTid, fgTid, true);
        bool attachedTgt = tgtTid != 0 && tgtTid != curTid && tgtTid != fgTid && AttachThreadInput(curTid, tgtTid, true);
        bool needAlt = GetForegroundWindow() != target;
        if (needAlt) keybd_event(VK_MENU, 0, 0, UIntPtr.Zero);
        try {
            if (IsIconic(target)) ShowWindow(target, 9);
            BringWindowToTop(target);
            SetForegroundWindow(target);
        } finally {
            if (needAlt) keybd_event(VK_MENU, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
            if (attachedTgt) AttachThreadInput(curTid, tgtTid, false);
            if (attachedFg) AttachThreadInput(curTid, fgTid, false);
        }
        try { SwitchToThisWindow(target, true); } catch { }

        System.Threading.Thread.Sleep(30);
        Check(640, 360);
        bool focused = BestHwnd != IntPtr.Zero && (ForegroundMatch || !Occluded);
        return new Dictionary<string, object> {
            {"focused", focused},
            {"movedToVirtualDisplay", movedToVirtual}
        };
    }

    public bool[] Check(int minWidth, int minHeight) {
        try {
            if (!SetProcessDpiAwarenessContext(new IntPtr(-4))) SetProcessDPIAware();
        } catch (EntryPointNotFoundException) { SetProcessDPIAware(); }
        long largest = 0;
        int bestTier = -1;
        int bestIconicTier = -1;
        WindowRect = null;
        BestHwnd = IntPtr.Zero;
        IconicHwnd = IntPtr.Zero;
        ForegroundMatch = false;
        Occluded = false;
        VirtualDisplayActive = false;
        if (visibleCandidates.Count == 0) return new bool[] { false, false };
        DetectVirtualDisplay();
        bool ready = false;
        RECT bestClientScreen = new RECT();
        EnumWindows(delegate(IntPtr hWnd, IntPtr lParam) {
            uint pid;
            GetWindowThreadProcessId(hWnd, out pid);
            if (!visibleCandidates.Contains(pid)) return true;
            if (!IsWindowVisible(hWnd) || IsCloaked(hWnd)) return true;
            int exStyle = GetWindowLongW(hWnd, GWL_EXSTYLE);
            if ((exStyle & WS_EX_TOOLWINDOW) != 0 || IsZeroOpacityLayered(hWnd, exStyle)) return true;
            int tier = 1;
            candidateTier.TryGetValue(pid, out tier);
            if (tier <= 0) return true;
            if (IsIconic(hWnd)) {
                if (tier > bestIconicTier) {
                    bestIconicTier = tier;
                    IconicHwnd = hWnd;
                }
                return true;
            }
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
            long area = (long)cw * (long)ch;
            if (cw < 320 || ch < 200) return true;
            if (tier < bestTier || (tier == bestTier && area <= largest)) return true;
            MONITORINFO info = new MONITORINFO();
            info.size = Marshal.SizeOf(typeof(MONITORINFO));
            if (!GetMonitorInfoW(MonitorFromWindow(hWnd, 2), ref info)) return true;
            int mw = info.monitor.Right - info.monitor.Left, mh = info.monitor.Bottom - info.monitor.Top;
            if (mw <= 0 || mh <= 0) return true;
            double x = origin.X - info.monitor.Left, y = origin.Y - info.monitor.Top;
            double l = Math.Max(0, x / mw), t = Math.Max(0, y / mh);
            double r = Math.Min(1, (x + cw) / mw), b = Math.Min(1, (y + ch) / mh);
            if (r <= l || b <= t) return true;
            bestTier = tier;
            largest = area;
            BestHwnd = hWnd;
            bestClientScreen = new RECT { Left = origin.X, Top = origin.Y, Right = origin.X + cw, Bottom = origin.Y + ch };
            WindowRect = new Dictionary<string,object> {
                {"left",l}, {"top",t}, {"right",r}, {"bottom",b},
                {"clientWidth",cw}, {"clientHeight",ch}, {"monitorWidth",mw}, {"monitorHeight",mh},
                {"fullscreen",l <= .01 && t <= .01 && r >= .99 && b >= .99}
            };
            return true;
        }, IntPtr.Zero);

        if (BestHwnd != IntPtr.Zero) {
            EvaluateOcclusion(bestClientScreen);
        } else if (IconicHwnd != IntPtr.Zero) {
            ForegroundMatch = false;
            Occluded = true;
        }

        return new bool[] { true, ready };
    }
}
'@

        if (!('GcWin32GameProbe' -as [type])) {
            $cacheRoot = if ($env:LOCALAPPDATA) { Join-Path $env:LOCALAPPDATA 'GameConnector\cache' } else { $null }
            $dllPath = if ($cacheRoot) { Join-Path $cacheRoot 'GcWin32GameProbe.v8.0.dll' } else { $null }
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
        if ($Operation -eq 'relocate-game-to-virtual') {
            Import-DisplayBridge
            $onVirtual = [GcDisplay]::Relocate($probe.BestHwnd)
            @{ running=[bool]$state[0]; gameOnVirtualDisplay=$onVirtual } | ConvertTo-Json -Compress
            break
        }
        if ($Operation -eq 'focus-game') {
            $focusRes = $probe.FocusBest()
            $stateAfter = @([bool]($probe.BestHwnd -ne [IntPtr]::Zero -or $probe.IconicHwnd -ne [IntPtr]::Zero -or $state[0]), [bool]($probe.WindowRect -ne $null -or $state[1]))
            @{
                running               = $stateAfter[0]
                windowReady           = $stateAfter[1]
                focused               = [bool]$focusRes['focused']
                movedToVirtualDisplay = [bool]$focusRes['movedToVirtualDisplay']
                foregroundMatch       = [bool]$probe.ForegroundMatch
                occluded              = [bool]$probe.Occluded
                virtualDisplayActive  = [bool]$probe.VirtualDisplayActive
                windowRect            = $probe.WindowRect
                observed              = $probe.Observed()
            } | ConvertTo-Json -Compress
            break
        }
        if ($env:GC_FOCUS_GAME -eq '1' -and ($probe.BestHwnd -ne [IntPtr]::Zero -or $probe.IconicHwnd -ne [IntPtr]::Zero)) {
            try { $null = $probe.FocusBest() } catch {}
        }
        $payload = [ordered]@{
            running     = [bool]$state[0]
            windowReady = [bool]($probe.WindowRect -ne $null -or $state[1])
            windowRect  = $probe.WindowRect
            observed    = $probe.Observed()
        }
        if ($state[0]) {
            $payload['foregroundMatch']      = [bool]$probe.ForegroundMatch
            $payload['occluded']             = [bool]$probe.Occluded
            $payload['gameOnVirtualDisplay'] = [bool]$probe.GameOnVirtualDisplay
            $payload['virtualDisplayActive'] = [bool]$probe.VirtualDisplayActive
        }
        $payload | ConvertTo-Json -Compress
    }
}
