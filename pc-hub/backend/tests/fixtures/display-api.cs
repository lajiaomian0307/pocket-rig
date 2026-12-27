// Inlined into GcDisplay in place of all native declarations by windows-display.test.ts.
    static readonly string scenario = Environment.GetEnvironmentVariable("GC_MOCK_SCENARIO");
    static bool split, validated, tested, single;
    static int settling, rejected;
    static DevMode panel = new DevMode { width=2560, height=1600, hz=165 };
    static DevMode monitor = new DevMode { x=2560, width=1920, height=1080, hz=60 };

    static int GetDisplayConfigBufferSizes(uint flags, out uint n, out uint m) {
        n = flags == 1 ? 5u : 2u; m = 3; return 0;
    }
    static Path Route(uint adapter, uint source, uint target, uint available) {
        var luid = new Luid { low=adapter };
        return new Path { available=available, flags=1, source=new Endpoint { adapter=luid, id=source },
            target=new Endpoint { adapter=luid, id=target } };
    }
    static int QueryDisplayConfig(uint flags, ref uint n, Path[] paths, ref uint m, Mode[] modes, IntPtr ptr) {
        if (single && flags != 1) {
            n = 1;
            paths[0] = Route(16611, 0, 4357, 1);
            return 0;
        }
        bool extended = split && settling-- <= 0;
        bool idd = extended && scenario == "native";
        paths[0] = Route(16611, extended && scenario != "virtual" && !idd ? 1u : 0u, 4357, 1);
        paths[1] = idd ? Route(27118, 1, 2, 1) : Route(16611, extended && scenario=="virtual" ? 1u : 0u, 100663555, 1);
        if (flags == 1) {
            paths[2] = Route(27118, 1, 2, 0);
            paths[3] = Route(16611, 1, 4357, 1);
            paths[4] = Route(16611, 1, 100663555, scenario == "virtual" ? 1u : 0u);
        }
        return 0;
    }
    static int DisplayConfigGetDeviceInfo(ref TargetName t) {
        t.path = t.header.id == 4357 ? "DISPLAY#CSO1610#test" : "DISPLAY#SMKD1CE#test";
        t.friendly = "monitor"; return 0;
    }
    static int DisplayConfigGetDeviceInfo(ref SourceName s) {
        s.name = s.header.adapter.low == 27118 || (scenario == "virtual" ? s.header.id == 1 :
            scenario != "native" && split && s.header.id == 0) ? "virtual" : "panel";
        return 0;
    }
    static int SetDisplayConfig(uint count, Path[] paths, uint m, Mode[] modes, uint flags) {
        if (count == 1) {
            Require(paths[0].target.id == 4357 && paths[0].flags == 1 && m == 0 && modes == null);
            if (flags == 0x460) {
                if (scenario == "single-denied") return 1610;
                validated = true;
            } else {
                Require(flags == 0x4a0 && validated);
                single = true;
            }
            return 0;
        }
        if (count == 0) {
            Require(rejected > 0 && paths == null && m == 0 && modes == null && (flags == 0x44 || flags == 0x84));
            if (scenario == "rejected") return 1610;
            Require(scenario == "native");
            settling = 2;
        } else {
            Require(count == 2 && paths[0].target.id == 4357 && paths[1].target.id == 100663555);
            Require(paths[0].flags == 1 && paths[1].flags == 1 && (flags == 0x460 || flags == 0x6a0));
            int moved = scenario == "virtual" ? 1 : 0;
            Require(paths[moved].source.id == 1 && paths[1-moved].source.id == 0);
            Require(paths[moved].source.mode == UInt32.MaxValue && paths[moved].target.mode == UInt32.MaxValue);
            if (scenario == "native" || scenario == "rejected") { rejected++; return 1610; }
        }
        if ((flags & 0x40) != 0) validated = true;
        else { Require(validated); split = true; }
        return 0;
    }
    static bool EnumDisplayDevices(string name, int index, ref Device device, uint flags) {
        device.flags = 1; return true;
    }
    static bool EnumDisplaySettingsEx(string name, int index, ref DevMode mode, uint flags) {
        if (index == -1) { mode = name == "panel" ? panel : monitor; return true; }
        Require(name == "virtual" && tested);
        if (index >= 3 || scenario == "current") return false;
        mode.width = index == 0 ? 1920 : 2560;
        mode.height = index == 0 ? 1080 : 1440;
        mode.hz = index == 1 ? 90 : 120;
        return true;
    }
    static int ChangeDisplaySettingsEx(string name, ref DevMode mode, IntPtr a, uint flags, IntPtr b) {
        Require(split && settling <= 0);
        if (flags == 2) {
            Require(name == "virtual" && (tested || (mode.width == 2560 && mode.height == 1440 && mode.hz == 144)));
            tested = true;
            return scenario == "current" || (scenario == "nearest" && mode.hz == 144) ? -2 : 0;
        }
        if (name == "panel") { Require(mode.fields == 0x20 && mode.hz == 165); panel = mode; }
        else { Require(tested && (scenario != "current" || mode.fields == 0x20)); monitor = mode; }
        return 0;
    }
    static int ChangeDisplaySettingsEx(string name, IntPtr mode, IntPtr a, uint flags, IntPtr b) { return 0; }
    static IntPtr MonitorFromWindow(IntPtr hwnd, uint flags) { throw new NotSupportedException(); }
    static bool GetMonitorInfo(IntPtr h, ref Monitor monitor) { throw new NotSupportedException(); }
    static bool SetWindowPos(IntPtr hwnd, IntPtr after, int x, int y, int w, int h, uint flags) { throw new NotSupportedException(); }
