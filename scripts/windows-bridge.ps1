# Internal bridge. Arguments supplied by games and pairing travel via env, never -Command.
param([Parameter(Mandatory)][ValidateSet('shortcut','icon','credential','save-credential','game-status','apply-nvenc')][string]$Operation)
$ErrorActionPreference='Stop'
[Console]::OutputEncoding=New-Object System.Text.UTF8Encoding($false)
switch ($Operation) {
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
    'apply-nvenc' {
        $cfgDir = $env:GC_APOLLO_CONFIG_DIR
        if (!$cfgDir -or $cfgDir -notmatch '^[a-zA-Z]:[\\/]' -or $cfgDir -match '[\x00-\x1f"<>|*]') {
            throw 'Invalid Apollo config directory.'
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
    'game-status' {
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

        $probeSource = @'
using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;
using System.Text;

public static class GcWin32GameProbe {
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

    public static bool[] Check(string targetExe, string workDir, int minWidth, int minHeight) {
        string workTrim = workDir.TrimEnd('\\', '/');
        bool matchDir = workTrim.Length > 3;
        string dirPrefix = workTrim + "\\";

        HashSet<uint> matched = new HashSet<uint>();
        List<KeyValuePair<uint, uint>> edges = new List<KeyValuePair<uint, uint>>();

        IntPtr snap = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
        if (snap != IntPtr.Zero && snap != new IntPtr(-1)) {
            try {
                PROCESSENTRY32 entry = new PROCESSENTRY32();
                entry.dwSize = (uint)Marshal.SizeOf(typeof(PROCESSENTRY32));
                if (Process32First(snap, ref entry)) {
                    do {
                        uint pid = entry.th32ProcessID;
                        uint ppid = entry.th32ParentProcessID;
                        if (pid != 0 && pid != 4) {
                            edges.Add(new KeyValuePair<uint, uint>(pid, ppid));
                            string img = GetProcessPath(pid);
                            if (!string.IsNullOrEmpty(img)) {
                                if (string.Equals(img, targetExe, StringComparison.OrdinalIgnoreCase) ||
                                    (matchDir && img.StartsWith(dirPrefix, StringComparison.OrdinalIgnoreCase))) {
                                    matched.Add(pid);
                                }
                            }
                        }
                    } while (Process32Next(snap, ref entry));
                }
            } finally {
                CloseHandle(snap);
            }
        }

        if (matched.Count == 0) {
            return new bool[] { false, false };
        }

        bool added = true;
        while (added) {
            added = false;
            for (int i = 0; i < edges.Count; i++) {
                uint child = edges[i].Key;
                uint parent = edges[i].Value;
                if (parent != 0 && matched.Contains(parent) && !matched.Contains(child)) {
                    matched.Add(child);
                    added = true;
                }
            }
        }

        bool ready = false;
        EnumWindows(delegate(IntPtr hWnd, IntPtr lParam) {
            uint pid;
            GetWindowThreadProcessId(hWnd, out pid);
            if (!matched.Contains(pid)) return true;
            if (!IsWindowVisible(hWnd) || IsIconic(hWnd)) return true;
            RECT rect;
            if (!GetWindowRect(hWnd, out rect)) return true;
            int w = rect.Right - rect.Left;
            int h = rect.Bottom - rect.Top;
            if (w >= minWidth && h >= minHeight) {
                ready = true;
                return false;
            }
            return true;
        }, IntPtr.Zero);

        return new bool[] { true, ready };
    }
}
'@

        if (!('GcWin32GameProbe' -as [type])) {
            $cacheRoot = if ($env:LOCALAPPDATA) { Join-Path $env:LOCALAPPDATA 'GameConnector\cache' } else { $null }
            $dllPath = if ($cacheRoot) { Join-Path $cacheRoot 'GcWin32GameProbe.v1.dll' } else { $null }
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

        $state = [GcWin32GameProbe]::Check($targetExe, $workDir, 640, 360)
        @{ running=[bool]$state[0]; windowReady=[bool]$state[1] } | ConvertTo-Json -Compress
    }
}
