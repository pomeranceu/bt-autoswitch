// Windows audio through COM: is something playing or recording, and the Bluetooth audio
// driver's one-shot reconnect / disconnect (KSPROPSETID_BtAudio), which is how tools like
// ToothTray connect headphones: Windows has no public API for it.
using System.Runtime.InteropServices;

namespace BtAutoSwitch;

static class Audio
{
    const int Render = 0, Capture = 1, StateActive = 1, StateAll = 0xF, ClsctxAll = 0x17;

    static IMMDeviceEnumerator Enumerator() =>
        (IMMDeviceEnumerator)Activator.CreateInstance(Type.GetTypeFromCLSID(new Guid("BCDE0395-E52F-467C-8E3D-C4579291692E"))!)!;

    static IEnumerable<IMMDevice> Endpoints(IMMDeviceEnumerator e, int flow, int states)
    {
        if (e.EnumAudioEndpoints(flow, states, out var col) != 0) yield break;
        col.GetCount(out var n);
        for (uint i = 0; i < n; i++)
            if (col.Item(i, out var d) == 0) yield return d;
    }

    /// An app has an active audio session (a running stream, audible or not) on any active endpoint.
    static bool AnySession(int flow)
    {
        try
        {
            var e = Enumerator();
            foreach (var dev in Endpoints(e, flow, StateActive))
            {
                var iid = typeof(IAudioSessionManager2).GUID;
                if (dev.Activate(ref iid, ClsctxAll, IntPtr.Zero, out var o) != 0) continue;
                if (((IAudioSessionManager2)o).GetSessionEnumerator(out var sessions) != 0) continue;
                sessions.GetCount(out var count);
                for (var i = 0; i < count; i++)
                    if (sessions.GetSession(i, out var s) == 0 && s.GetState(out var st) == 0 && st == 1) return true;
            }
        }
        catch (COMException) { } // audio service restarting: treat as silence
        return false;
    }

    public static bool Playing() => AnySession(Render);
    public static bool Recording() => AnySession(Capture);

    /// Send the one-shot reconnect (0) or disconnect (1) to every audio endpoint of the headphones.
    public static bool BtAudio(string address, bool connect)
    {
        var hex = address.Replace(":", "");
        var done = false;
        var e = Enumerator();
        foreach (var flow in new[] { Render, Capture })
            foreach (var ep in Endpoints(e, flow, StateAll))
            {
                try
                {
                    var iid = typeof(IDeviceTopology).GUID;
                    if (ep.Activate(ref iid, ClsctxAll, IntPtr.Zero, out var o) != 0) continue;
                    var topo = (IDeviceTopology)o;
                    if (topo.GetConnector(0, out var conn) != 0) continue;
                    if (conn.GetDeviceIdConnectedTo(out var filterId) != 0) continue;
                    // the driver's device path holds the Bluetooth address: ...&0&B054768AB8D4_C00000000#...
                    if (!filterId.Contains(hex, StringComparison.OrdinalIgnoreCase)) continue;
                    if (e.GetDevice(filterId, out var filter) != 0) continue;
                    var ks = typeof(IKsControl).GUID;
                    if (filter.Activate(ref ks, ClsctxAll, IntPtr.Zero, out var k) != 0) continue;
                    var prop = new KsProperty
                    {
                        Set = new Guid("7FA06C40-B8F6-4C7E-8556-E8C33A12E54D"),
                        Id = connect ? 0u : 1u,
                        Flags = 1, // KSPROPERTY_TYPE_GET
                    };
                    if (((IKsControl)k).KsProperty(ref prop, (uint)Marshal.SizeOf<KsProperty>(), IntPtr.Zero, 0, out _) == 0) done = true;
                    if (connect && done) return true; // one endpoint brings the whole device
                }
                catch (COMException) { }
            }
        return done;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct KsProperty { public Guid Set; public uint Id; public uint Flags; }

    [ComImport, Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IMMDeviceEnumerator
    {
        [PreserveSig] int EnumAudioEndpoints(int dataFlow, int stateMask, out IMMDeviceCollection devices);
        [PreserveSig] int GetDefaultAudioEndpoint(int dataFlow, int role, out IMMDevice device);
        [PreserveSig] int GetDevice([MarshalAs(UnmanagedType.LPWStr)] string id, out IMMDevice device);
    }

    [ComImport, Guid("0BD7A1BE-7A1A-44DB-8397-CC5392387B5E"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IMMDeviceCollection
    {
        [PreserveSig] int GetCount(out uint count);
        [PreserveSig] int Item(uint index, out IMMDevice device);
    }

    [ComImport, Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IMMDevice
    {
        [PreserveSig] int Activate(ref Guid iid, int clsCtx, IntPtr activationParams, [MarshalAs(UnmanagedType.IUnknown)] out object o);
    }

    [ComImport, Guid("77AA99A0-1BD6-484F-8BC7-2C654C9A9B6F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IAudioSessionManager2
    {
        [PreserveSig] int GetAudioSessionControl(IntPtr guid, int flags, out IntPtr control);
        [PreserveSig] int GetSimpleAudioVolume(IntPtr guid, int flags, out IntPtr volume);
        [PreserveSig] int GetSessionEnumerator(out IAudioSessionEnumerator sessions);
    }

    [ComImport, Guid("E2F5BB11-0570-40CA-ACDD-3AA01277DEE8"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IAudioSessionEnumerator
    {
        [PreserveSig] int GetCount(out int count);
        [PreserveSig] int GetSession(int index, out IAudioSessionControl session);
    }

    [ComImport, Guid("F4B1A599-7266-4319-A8CA-E70ACB11E8CD"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IAudioSessionControl
    {
        [PreserveSig] int GetState(out int state); // 0 inactive, 1 active, 2 expired
    }

    [ComImport, Guid("2A07407E-6497-4A18-9787-32F79BD0D98F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IDeviceTopology
    {
        [PreserveSig] int GetConnectorCount(out uint count);
        [PreserveSig] int GetConnector(uint index, out IConnector connector);
    }

    [ComImport, Guid("9C2C4058-23F5-41DE-877A-DF3AF236A09E"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IConnector
    {
        [PreserveSig] int GetConnectorType(out int type);
        [PreserveSig] int GetDataFlow(out int flow);
        [PreserveSig] int ConnectTo(IConnector other);
        [PreserveSig] int Disconnect();
        [PreserveSig] int IsConnected([MarshalAs(UnmanagedType.Bool)] out bool connected);
        [PreserveSig] int GetConnectedTo(out IConnector other);
        [PreserveSig] int GetConnectorIdConnectedTo([MarshalAs(UnmanagedType.LPWStr)] out string id);
        [PreserveSig] int GetDeviceIdConnectedTo([MarshalAs(UnmanagedType.LPWStr)] out string id);
    }

    [ComImport, Guid("28F54685-06FD-11D2-B27A-00A0C9223196"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IKsControl
    {
        [PreserveSig] int KsProperty(ref KsProperty property, uint length, IntPtr data, uint dataLength, out uint returned);
    }
}
