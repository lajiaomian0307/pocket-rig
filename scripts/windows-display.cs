using System;
using System.Runtime.InteropServices;

// CCD target identities are authoritative even in Clone, where GDI exposes
// just one source name for two targets. Refuse ambiguous / multi-head writes.
public static class GcDisplay {
    [StructLayout(LayoutKind.Sequential)]
    struct Luid { public uint low, high; }
    [StructLayout(LayoutKind.Sequential)]
    struct Endpoint {
        public Luid adapter;
        public uint id, mode;
        public bool Same(Endpoint other) {
            return adapter.low == other.adapter.low && adapter.high == other.adapter.high && id == other.id;
        }
    }
    [StructLayout(LayoutKind.Sequential)]
    struct Path {
        public Endpoint source;
        public uint sourceStatus;
        public Endpoint target;
        public uint technology, rotation, scaling, numerator, denominator, scan, available, targetStatus, flags;
    }
    [StructLayout(LayoutKind.Sequential, Size=64)]
    struct Mode { public uint type, id; public Luid adapter; }
    [StructLayout(LayoutKind.Sequential)]
    struct Header {
        public uint type, size;
        public Luid adapter;
        public uint id;
        public Header(uint kind, Type structure, Endpoint endpoint) {
            type = kind; size = (uint)Marshal.SizeOf(structure);
            adapter = endpoint.adapter; id = endpoint.id;
        }
    }
    [StructLayout(LayoutKind.Sequential, CharSet=CharSet.Unicode)]
    struct TargetName {
        public Header header;
        public uint flags, technology;
        public ushort manufacturer, product;
        public uint connector;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst=64)] public string friendly;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst=128)] public string path;
    }
    [StructLayout(LayoutKind.Sequential, CharSet=CharSet.Unicode)]
    struct SourceName {
        public Header header;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst=32)] public string name;
    }
    [StructLayout(LayoutKind.Explicit, Size=220)]
    struct DevMode {
        [FieldOffset(68)] public ushort size;
        [FieldOffset(72)] public uint fields;
        [FieldOffset(76)] public int x;
        [FieldOffset(80)] public int y;
        [FieldOffset(172)] public int width;
        [FieldOffset(176)] public int height;
        [FieldOffset(184)] public int hz;
    }
    [StructLayout(LayoutKind.Explicit, Size=840)]
    struct Device {
        [FieldOffset(0)] public int size;
        [FieldOffset(324)] public int flags;
    }
    [StructLayout(LayoutKind.Sequential, CharSet=CharSet.Unicode)]
    struct Monitor {
        public int size, left, top, right, bottom, wl, wt, wr, wb, flags;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst=32)] public string name;
    }
    [DllImport("user32.dll")] static extern int GetDisplayConfigBufferSizes(uint flags, out uint paths, out uint modes);
    [DllImport("user32.dll")] static extern int QueryDisplayConfig(uint flags, ref uint count, [Out] Path[] paths,
        ref uint modes, [Out] Mode[] info, IntPtr topology);
    [DllImport("user32.dll")] static extern int SetDisplayConfig(uint count, Path[] paths, uint modes, Mode[] info, uint flags);
    [DllImport("user32.dll")] static extern int DisplayConfigGetDeviceInfo(ref TargetName info);
    [DllImport("user32.dll")] static extern int DisplayConfigGetDeviceInfo(ref SourceName info);
    [DllImport("user32.dll", CharSet=CharSet.Unicode)] static extern bool EnumDisplaySettingsEx(string name, int index, ref DevMode dm, uint flags);
    [DllImport("user32.dll", CharSet=CharSet.Unicode)] static extern bool EnumDisplayDevices(string name, int index, ref Device device, uint flags);
    [DllImport("user32.dll", CharSet=CharSet.Unicode)] static extern int ChangeDisplaySettingsEx(string name, ref DevMode dm, IntPtr window, uint flags, IntPtr param);
    [DllImport("user32.dll", CharSet=CharSet.Unicode)] static extern int ChangeDisplaySettingsEx(string name, IntPtr dm, IntPtr window, uint flags, IntPtr param);
    [DllImport("user32.dll")] static extern IntPtr MonitorFromWindow(IntPtr hwnd, uint flags);
    [DllImport("user32.dll", CharSet=CharSet.Unicode)] static extern bool GetMonitorInfo(IntPtr handle, ref Monitor info);
    [DllImport("user32.dll")] static extern bool SetWindowPos(IntPtr hwnd, IntPtr after, int x, int y, int width, int height, uint flags);

    static void Check(int result) {
        if (result != 0) throw new InvalidOperationException("Display API failed: " + result);
    }
    static void Require(bool condition) {
        if (!condition) throw new InvalidOperationException("Unsafe or unavailable display configuration.");
    }

    static Path[] Query(uint flags, out Mode[] modes) {
        for (int retry = 0; retry < 3; retry++) {
            uint n, m;
            Check(GetDisplayConfigBufferSizes(flags, out n, out m));
            var paths = new Path[n];
            modes = new Mode[m];
            int error = QueryDisplayConfig(flags, ref n, paths, ref m, modes, IntPtr.Zero);
            if (error == 122) continue;
            Check(error);
            Array.Resize(ref paths, (int)n);
            Array.Resize(ref modes, (int)m);
            return paths;
        }
        throw new InvalidOperationException("Changing display configuration.");
    }

    static bool Sudo(Path path) {
        var t = new TargetName { header = new Header(2, typeof(TargetName), path.target) };
        Check(DisplayConfigGetDeviceInfo(ref t));
        return t.path.IndexOf("#SMKD1CE#", StringComparison.OrdinalIgnoreCase) >= 0 ||
               t.path.IndexOf(@"MONITOR\SMKD1CE\", StringComparison.OrdinalIgnoreCase) >= 0 ||
               t.friendly.Equals("SudoMaker", StringComparison.OrdinalIgnoreCase) ||
               t.friendly.StartsWith("SudoMaker ", StringComparison.OrdinalIgnoreCase);
    }

    static string Source(Path p) {
        var s = new SourceName { header = new Header(1, typeof(SourceName), p.source) };
        Check(DisplayConfigGetDeviceInfo(ref s));
        Require(!String.IsNullOrEmpty(s.name));
        return s.name;
    }

    static DevMode Current(string name) {
        var dm = new DevMode { size = 220 };
        Require(EnumDisplaySettingsEx(name, -1, ref dm, 0) && dm.width > 0 && dm.height > 0);
        return dm;
    }

    sealed class Screen {
        public Path path;
        public string name;
        public DevMode dm;
        public Screen(Path p) {
            path = p;
            name = Source(p);
            dm = Current(name);
        }
        public object Rect() {
            return new { left = dm.x, top = dm.y, right = dm.x + dm.width, bottom = dm.y + dm.height };
        }
    }

    sealed class View {
        public Screen v, p;
        public Mode[] modes;
        public bool clone;
        public View() {
            var active = Query(2, out modes);
            Require(active.Length > 0 && active.Length <= 2);
            foreach (var path in active) {
                Require((path.flags & 1) != 0);
                if (Sudo(path)) {
                    Require(v == null && path.available != 0);
                    v = new Screen(path);
                } else {
                    Require(p == null);
                    p = new Screen(path);
                }
            }
            clone = p != null && v != null && p.path.source.Same(v.path.source);
        }
        public object Report() {
            return new {
                topology = v == null ? "single_physical" : p == null ? "virtual_only" : clone ? "cloned" : "extended",
                physicalActive = p != null, virtualActive = v != null, clonedWithPhysical = clone,
                virtualDeviceName = v == null ? null : v.name,
                virtualIsPrimary = v != null && !clone && v.dm.x == 0 && v.dm.y == 0,
                physicalRect = p == null ? null : p.Rect(), virtualRect = v == null ? null : v.Rect(),
                virtualDisplayWidth = v == null ? (int?)null : v.dm.width,
                virtualDisplayHeight = v == null ? (int?)null : v.dm.height,
                virtualDisplayHz = v == null ? (int?)null : v.dm.hz
            };
        }
        public void RequirePair() {
            Require(p != null && v != null && !clone && p.name != v.name);
            var device = new Device { size = 840 };
            Require(EnumDisplayDevices(v.name, 0, ref device, 0) && (device.flags & 1) != 0);
        }
    }

    public static object Read() {
        try { return new View().Report(); }
        catch (InvalidOperationException) {
            return new {
                topology = "unknown", physicalActive = false, virtualActive = false, clonedWithPhysical = false,
                virtualDeviceName = (string)null, virtualIsPrimary = false,
                physicalRect = (object)null, virtualRect = (object)null
            };
        }
    }

    static void RequireSameClone(View before) {
        var live = new View();
        Require(live.clone && live.p.path.target.Same(before.p.path.target)
            && live.v.path.target.Same(before.v.path.target)
            && live.p.path.source.Same(before.p.path.source));
    }

    static View WaitForExtended() {
        // A new IDD source may not yet have a GDI name or a current mode.
        var clock = System.Diagnostics.Stopwatch.StartNew();
        do {
            try {
                var live = new View();
                live.RequirePair();
                return live;
            } catch (InvalidOperationException) {
                System.Threading.Thread.Sleep(75);
            }
        } while (clock.ElapsedMilliseconds < 1500);
        throw new InvalidOperationException("CCD did not expose an independent SudoVDA and physical display.");
    }

    static Path ChooseModes(Path path) {
        path.source.mode = path.target.mode = UInt32.MaxValue;
        path.flags = 1;
        path.numerator = path.denominator = path.scan = 0;
        return path;
    }

    static View Extend(View view) {
        Require(view.clone);
        const uint supplied = 0x20, allowChanges = 0x400, validate = 0x40, apply = 0x80, save = 0x200;
        const uint nativeExtend = 0x04;
        Mode[] unused;
        var all = Query(1, out unused);
        // Prefer moving SudoVDA, preserving the laptop path and modes. A projected
        // clone may expose spare GPU sources only for the panel. In that case
        // retain the virtual source and let CCD choose both independent modes.
        foreach (var moving in new [] { view.v, view.p }) {
            bool moveVirtual = moving == view.v;
            foreach (var candidate in all) {
                if (candidate.available == 0 || !candidate.target.Same(moving.path.target) ||
                    candidate.source.Same(moving.path.source)) continue;
                var moved = ChooseModes(candidate);
                moved.rotation = moving.path.rotation;
                moved.scaling = moving.path.scaling;
                var paths = moveVirtual ? new [] { view.p.path, moved }
                                        : new [] { moved, ChooseModes(view.v.path) };
                var modes = moveVirtual ? view.modes : null;
                uint count = moveVirtual ? (uint)modes.Length : 0;
                const uint flags = supplied | allowChanges;
                if (SetDisplayConfig(2, paths, count, modes, flags | validate) != 0) continue;
                RequireSameClone(view);
                Check(SetDisplayConfig(2, paths, count, modes, flags | apply | save));
                return WaitForExtended();
            }
        }
        // Native Extend can migrate SudoVDA back to its own IDD adapter. This
        // topology flag must not be combined with supplied paths or SAVE.
        Check(SetDisplayConfig(0, null, 0, null, nativeExtend | validate));
        RequireSameClone(view);
        Check(SetDisplayConfig(0, null, 0, null, nativeExtend | apply));
        return WaitForExtended();
    }

    const uint position = 0x20, resolutionAndHz = 0x580000;
    const uint stage = 0x10000001, primary = 0x10, test = 2;

    static void Set(Screen screen, DevMode mode, uint options) {
        Check(ChangeDisplaySettingsEx(screen.name, ref mode, IntPtr.Zero, options, IntPtr.Zero));
    }

    static DevMode VirtualMode(Screen screen, int width, int height, int hz) {
        var requested = screen.dm;
        requested.fields = resolutionAndHz;
        requested.width = width; requested.height = height; requested.hz = hz;
        if (ChangeDisplaySettingsEx(screen.name, ref requested, IntPtr.Zero, test, IntPtr.Zero) == 0)
            return requested;

        // SudoVDA can publish custom modes late. Prefer the closest resolution,
        // then the closest refresh, without exceeding the requested ceiling.
        var choices = new System.Collections.Generic.SortedDictionary<long, DevMode>();
        for (int i = 0; i < 4096; i++) {
            var mode = new DevMode { size = 220 };
            if (!EnumDisplaySettingsEx(screen.name, i, ref mode, 0)) break;
            if (mode.width < 640 || mode.height < 360 || mode.hz < 30 ||
                mode.width > width || mode.height > height || mode.hz > hz) continue;
            long dx = width - mode.width, dy = height - mode.height;
            choices[(dx * dx + dy * dy) * 1000 + hz - mode.hz] = mode;
        }
        foreach (var candidate in choices.Values) {
            var mode = candidate;
            mode.fields = resolutionAndHz;
            if (ChangeDisplaySettingsEx(screen.name, ref mode, IntPtr.Zero, test, IntPtr.Zero) == 0) return mode;
        }
        // Still position both displays even if the driver rejects every mode.
        return screen.dm;
    }

    static void Arrange(View view, int width, int height, int hz, bool virtualPrimary, bool restore) {
        view.RequirePair();
        var v = view.v.dm;
        var p = view.p.dm;
        if (!restore && (v.width != width || v.height != height || v.hz != hz))
            v = VirtualMode(view.v, width, height, hz);
        bool change = v.width != view.v.dm.width || v.height != view.v.dm.height || v.hz != view.v.dm.hz;
        v.x = view.v.dm.x; v.y = view.v.dm.y;
        if (!change && (virtualPrimary ? v.x == 0 && v.y == 0 && p.x == v.width && p.y == 0
                                      : p.x == 0 && p.y == 0 && (restore || v.x == p.width && v.y == 0))) return;
        p.fields = position;
        v.fields = change ? position | resolutionAndHz : position;
        p.y = v.y = 0;
        v.x = virtualPrimary ? 0 : p.width;
        p.x = virtualPrimary ? v.width : 0;
        // Recheck identity after mode validation and before staging GDI writes.
        var live = new View();
        live.RequirePair();
        Require(live.v.name == view.v.name && live.p.name == view.p.name &&
                live.v.path.target.Same(view.v.path.target) && live.p.path.target.Same(view.p.path.target));
        try {
            Set(view.v, v, stage | (virtualPrimary ? primary : 0));
            Set(view.p, p, stage | (virtualPrimary ? 0 : primary));
            Check(ChangeDisplaySettingsEx(null, IntPtr.Zero, IntPtr.Zero, 0, IntPtr.Zero));
        } catch {
            // Undo pending registry edits only while both source identities still match.
            var now = new View();
            now.RequirePair();
            if (now.v.name == view.v.name && now.p.name == view.p.name) {
                v = view.v.dm; p = view.p.dm;
                v.fields = position | resolutionAndHz;
                p.fields = position;
                Set(view.v, v, stage | (v.x == 0 && v.y == 0 ? primary : 0));
                Set(view.p, p, stage | (p.x == 0 && p.y == 0 ? primary : 0));
                Check(ChangeDisplaySettingsEx(null, IntPtr.Zero, IntPtr.Zero, 0, IntPtr.Zero));
            }
            throw;
        }
    }

    public static object Ensure(int width, int height, int hz, bool virtualPrimary) {
        Require(width >= 640 && width <= 3840 && height >= 360 && height <= 2160 &&
                width % 2 == 0 && height % 2 == 0 && hz >= 30 && hz <= 240);
        var view = new View();
        if (view.clone) view = Extend(view);
        Arrange(view, width, height, hz, virtualPrimary, false);
        return Read();
    }

    public static object Restore() {
        var view = new View();
        if (view.v == null) return view.Report();
        if (view.p == null) {
            // Allow only the built-in panel to rejoin an active SudoVDA desktop.
            Mode[] unused;
            foreach (var path in Query(1, out unused)) {
                if (path.available == 0 || path.source.Same(view.v.path.source) ||
                    (path.technology != 0x80000000 && path.technology != 11 && path.technology != 6)) continue;
                var p = path;
                p.source.mode = p.target.mode = UInt32.MaxValue;
                p.flags = 1;
                p.numerator = p.denominator = p.scan = 0;
                var paths = new [] { view.v.path, p };
                uint count = (uint)view.modes.Length;
                if (SetDisplayConfig(2, paths, count, view.modes, 0x20 | 0x400 | 0x40) != 0) continue;
                var live = new View();
                Require(live.p == null && live.v.path.target.Same(view.v.path.target));
                Check(SetDisplayConfig(2, paths, count, view.modes, 0x20 | 0x400 | 0x80 | 0x200));
                view = new View();
                break;
            }
        }
        if (view.clone) view = Extend(view);
        Arrange(view, 0, 0, 0, false, true);
        return Read();
    }

    public static object RestoreSinglePhysical() {
        var view = new View();
        if (view.v == null) return view.Report();
        if (view.p == null) {
            Restore();
            view = new View();
        }
        Require(view.p != null);
        var paths = new [] { ChooseModes(view.p.path) };
        const uint supplied = 0x20, allowChanges = 0x400, validate = 0x40, apply = 0x80;
        Check(SetDisplayConfig(1, paths, 0, null, supplied | allowChanges | validate));
        var live = new View();
        Require(live.p != null && live.p.path.target.Same(view.p.path.target));
        Check(SetDisplayConfig(1, paths, 0, null, supplied | allowChanges | apply));
        return Read();
    }

    static string WindowMonitor(IntPtr hwnd) {
        var monitor = new Monitor { size = Marshal.SizeOf(typeof(Monitor)) };
        Require(GetMonitorInfo(MonitorFromWindow(hwnd, 0), ref monitor));
        return monitor.name;
    }

    public static bool Relocate(IntPtr hwnd) {
        if (hwnd == IntPtr.Zero) return false;
        var view = new View();
        view.RequirePair();
        if (WindowMonitor(hwnd) == view.p.name) {
            var v = view.v.dm;
            Require(SetWindowPos(hwnd, IntPtr.Zero, v.x, v.y, v.width, v.height, 0x14));
        }
        return WindowMonitor(hwnd) == view.v.name;
    }
}
