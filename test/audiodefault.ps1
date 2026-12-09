# Sets or reports the Windows default audio render endpoint.
# Verification tool for the sound-device plugin: the only honest way to test "follow the system"
# is to actually move the system default and watch what the game does.
param(
    [switch]$List,
    [string]$Set,
    [switch]$Default,
    [switch]$Restore,
    [int]$Role = 0            # 0 = console, 1 = multimedia, 2 = communications
)

$ErrorActionPreference = 'Stop'

if (-not ('AudioEndpoint' -as [type])) {
    Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;

namespace AudioEndpoint
{
    [StructLayout(LayoutKind.Sequential)]
    public struct PROPERTYKEY
    {
        public Guid fmtid;
        public int pid;
    }

    [StructLayout(LayoutKind.Explicit)]
    public struct PROPVARIANT
    {
        [FieldOffset(0)] public short vt;
        [FieldOffset(8)] public IntPtr pointer;
    }

    [ComImport, Guid("886d8eeb-8cf2-4446-8d02-cdba1dbdcf99"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IPropertyStore
    {
        int GetCount(out int count);
        int GetAt(int index, out PROPERTYKEY key);
        int GetValue(ref PROPERTYKEY key, out PROPVARIANT value);
        int SetValue(ref PROPERTYKEY key, ref PROPVARIANT value);
        int Commit();
    }

    [ComImport, Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IMMDevice
    {
        int Activate(ref Guid iid, int clsCtx, IntPtr activationParams,
                     [MarshalAs(UnmanagedType.IUnknown)] out object iface);
        int OpenPropertyStore(int access, out IPropertyStore store);
        int GetId([MarshalAs(UnmanagedType.LPWStr)] out string id);
        int GetState(out int state);
    }

    [ComImport, Guid("0BD7A1BE-7A1A-44DB-8397-CC5392387B5E"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IMMDeviceCollection
    {
        int GetCount(out int count);
        int Item(int index, out IMMDevice device);
    }

    [ComImport, Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IMMDeviceEnumerator
    {
        int EnumAudioEndpoints(int dataFlow, int stateMask, out IMMDeviceCollection devices);
        int GetDefaultAudioEndpoint(int dataFlow, int role, out IMMDevice device);
        int GetDevice([MarshalAs(UnmanagedType.LPWStr)] string id, out IMMDevice device);
        int RegisterEndpointNotificationCallback(IntPtr callback);
        int UnregisterEndpointNotificationCallback(IntPtr callback);
    }

    [ComImport, Guid("BCDE0395-E52F-467C-8E3D-C4579291692E")]
    public class MMDeviceEnumeratorComObject { }

    [ComImport, Guid("870af99c-171d-4f9e-af0d-e63df40c2bc9")]
    public class PolicyConfigClient { }

    // Undocumented but stable since Windows 7. Only SetDefaultEndpoint is called; the methods
    // before it exist to keep the vtable slot order correct.
    [ComImport, Guid("f8679f50-850a-41cf-9c72-430f290290c8"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IPolicyConfig
    {
        int GetMixFormat([MarshalAs(UnmanagedType.LPWStr)] string id, out IntPtr format);
        int GetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string id, int bDefault, out IntPtr format);
        int ResetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string id);
        int SetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string id, IntPtr endpoint, IntPtr mix);
        int GetProcessingPeriod([MarshalAs(UnmanagedType.LPWStr)] string id, int bDefault, out long def, out long min);
        int SetProcessingPeriod([MarshalAs(UnmanagedType.LPWStr)] string id, ref long period);
        int GetShareMode([MarshalAs(UnmanagedType.LPWStr)] string id, out IntPtr mode);
        int SetShareMode([MarshalAs(UnmanagedType.LPWStr)] string id, IntPtr mode);
        int GetPropertyValue([MarshalAs(UnmanagedType.LPWStr)] string id, int bFx, ref PROPERTYKEY key, out PROPVARIANT value);
        int SetPropertyValue([MarshalAs(UnmanagedType.LPWStr)] string id, int bFx, ref PROPERTYKEY key, ref PROPVARIANT value);
        int SetDefaultEndpoint([MarshalAs(UnmanagedType.LPWStr)] string id, int role);
        int SetEndpointVisibility([MarshalAs(UnmanagedType.LPWStr)] string id, int visible);
    }

    public static class Api
    {
        const int eRender = 0;
        const int eConsole = 0;
        const int DEVICE_STATE_ACTIVE = 1;
        const int STGM_READ = 0;

        static readonly PROPERTYKEY PKEY_FriendlyName = new PROPERTYKEY
        {
            fmtid = new Guid("a45c254e-df1c-4efd-8020-67d146a850e0"),
            pid = 14
        };

        static IMMDeviceEnumerator Enumerator()
        {
            return (IMMDeviceEnumerator)new MMDeviceEnumeratorComObject();
        }

        public static string FriendlyName(IMMDevice device)
        {
            IPropertyStore store;
            if (device.OpenPropertyStore(STGM_READ, out store) != 0) return "<no store>";
            PROPERTYKEY key = PKEY_FriendlyName;
            PROPVARIANT value;
            if (store.GetValue(ref key, out value) != 0) return "<no value>";
            if (value.vt != 31) return "<vt " + value.vt + ">";
            return Marshal.PtrToStringUni(value.pointer);
        }

        public static string[] List()
        {
            IMMDeviceEnumerator enumerator = Enumerator();
            IMMDeviceCollection collection;
            int hr = enumerator.EnumAudioEndpoints(eRender, DEVICE_STATE_ACTIVE, out collection);
            if (hr != 0) throw new COMException("EnumAudioEndpoints", hr);
            int count;
            collection.GetCount(out count);
            string[] result = new string[count];
            for (int i = 0; i < count; i++)
            {
                IMMDevice device;
                collection.Item(i, out device);
                string id;
                device.GetId(out id);
                result[i] = id + "\t" + FriendlyName(device);
            }
            return result;
        }

        public static string DefaultId(int role)
        {
            IMMDevice device;
            int hr = Enumerator().GetDefaultAudioEndpoint(eRender, role, out device);
            if (hr != 0) return null;
            string id;
            device.GetId(out id);
            return id;
        }

        public static string DefaultName(int role)
        {
            IMMDevice device;
            int hr = Enumerator().GetDefaultAudioEndpoint(eRender, role, out device);
            if (hr != 0) return null;
            return FriendlyName(device);
        }

        public static int SetDefault(string id, int role)
        {
            IPolicyConfig policy = (IPolicyConfig)new PolicyConfigClient();
            return policy.SetDefaultEndpoint(id, role);
        }
    }
}
'@
}

switch ($true) {
    $List {
        foreach ($line in [AudioEndpoint.Api]::List()) {
            $id, $name = $line -split "`t", 2
            "{0}  {1}" -f $id, $name
        }
        break
    }
    $Default {
        "id   = " + [AudioEndpoint.Api]::DefaultId($Role)
        "name = " + [AudioEndpoint.Api]::DefaultName($Role)
        break
    }
    $Restore {
        $id = [IO.File]::ReadAllText($PSScriptRoot + '\default-before.txt').Trim()
        $hr = [AudioEndpoint.Api]::SetDefault($id, $Role)
        "SetDefault hr=0x{0:X8} -> {1}" -f $hr, [AudioEndpoint.Api]::DefaultName($Role)
        break
    }
    default {
        if (-not $Set) { throw 'pass -List, -Default, -Set <id|name fragment> or -Restore' }
        $match = @()
        foreach ($line in [AudioEndpoint.Api]::List()) {
            $id, $name = $line -split "`t", 2
            if ($id -eq $Set -or $name -like "*$Set*") { $match += ,@($id, $name) }
        }
        if ($match.Count -eq 0) { throw "no render endpoint matches '$Set'" }
        if ($match.Count -gt 1) {
            $match | ForEach-Object { "  ambiguous: " + $_[1] }
            throw "ambiguous '$Set'"
        }
        $current = [AudioEndpoint.Api]::DefaultId($Role)
        [IO.File]::WriteAllText($PSScriptRoot + '\default-before.txt', $current)
        $hr = [AudioEndpoint.Api]::SetDefault($match[0][0], $Role)
        "was = $current"
        "SetDefault hr=0x{0:X8}" -f $hr
        "now = {0}  ({1})" -f [AudioEndpoint.Api]::DefaultName($Role), [AudioEndpoint.Api]::DefaultId($Role)
    }
}
