using System.Runtime.InteropServices;

namespace BtFileSync.App.Services;

/// <summary>
/// Prevents Windows from entering Sleep/Modern Standby while Bluetooth is connected or transferring.
/// Screensaver alone does not drop sockets, whereas System Sleep suspends the Bluetooth radio.
/// </summary>
public static class PowerKeepAwake
{
    private const uint EsContinuous = 0x80000000;
    private const uint EsSystemRequired = 0x00000001;
    private const uint EsDisplayRequired = 0x00000002;

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern uint SetThreadExecutionState(uint esFlags);

    public static void PreventSleep(bool keepDisplayOn = false)
    {
        var flags = EsContinuous | EsSystemRequired;
        if (keepDisplayOn) flags |= EsDisplayRequired;
        SetThreadExecutionState(flags);
    }

    public static void AllowSleep()
    {
        SetThreadExecutionState(EsContinuous);
    }
}
