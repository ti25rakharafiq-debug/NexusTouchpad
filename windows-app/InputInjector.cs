using System.Runtime.InteropServices;

namespace NexusTouchpadPC;

/// <summary>Thread-safe wrapper around user32 SendInput.</summary>
internal sealed class InputInjector
{
    private const uint INPUT_MOUSE = 0;
    private const uint INPUT_KEYBOARD = 1;

    private const uint MOUSEEVENTF_MOVE = 0x0001;
    private const uint MOUSEEVENTF_LEFTDOWN = 0x0002;
    private const uint MOUSEEVENTF_LEFTUP = 0x0004;
    private const uint MOUSEEVENTF_RIGHTDOWN = 0x0008;
    private const uint MOUSEEVENTF_RIGHTUP = 0x0010;
    private const uint MOUSEEVENTF_MIDDLEDOWN = 0x0020;
    private const uint MOUSEEVENTF_MIDDLEUP = 0x0040;
    private const uint MOUSEEVENTF_WHEEL = 0x0800;
    private const uint MOUSEEVENTF_HWHEEL = 0x1000;

    private const uint KEYEVENTF_EXTENDEDKEY = 0x0001;
    private const uint KEYEVENTF_KEYUP = 0x0002;
    private const uint KEYEVENTF_UNICODE = 0x0004;

    private const ushort VK_BACK = 0x08;
    private const ushort VK_TAB = 0x09;
    private const ushort VK_RETURN = 0x0D;
    private const ushort VK_CONTROL = 0x11;
    private const ushort VK_MENU = 0x12;
    private const ushort VK_LEFT = 0x25;
    private const ushort VK_RIGHT = 0x27;
    private const ushort VK_VOLUME_DOWN = 0xAE;
    private const ushort VK_VOLUME_UP = 0xAF;

    private const byte ButtonLeft = 0x01;
    private const byte ButtonRight = 0x02;
    private const byte ButtonMiddle = 0x04;

    private const int ScrollStep = 40;
    private const int ZoomStep = 120;

    private readonly object _sync = new();
    private byte _buttons;

    public void ApplyMouse(byte buttons, sbyte dx, sbyte dy, sbyte wheelY, sbyte wheelX)
    {
        lock (_sync)
        {
            var inputs = new List<INPUT>(6);
            AddButtonChanges(inputs, (byte)(buttons & 0x07));
            if (dx != 0 || dy != 0) inputs.Add(Mouse(MOUSEEVENTF_MOVE, dx, dy, 0));
            if (wheelY != 0) inputs.Add(Mouse(MOUSEEVENTF_WHEEL, 0, 0, wheelY * ScrollStep));
            if (wheelX != 0) inputs.Add(Mouse(MOUSEEVENTF_HWHEEL, 0, 0, wheelX * ScrollStep));
            Send(inputs);
        }
    }

    public void Zoom(sbyte delta)
    {
        if (delta == 0) return;
        lock (_sync)
        {
            Send(new List<INPUT>
            {
                Key(VK_CONTROL, false),
                Mouse(MOUSEEVENTF_WHEEL, 0, 0, delta * ZoomStep),
                Key(VK_CONTROL, true),
            });
        }
    }

    public void Shortcut(byte action)
    {
        lock (_sync)
        {
            switch (action)
            {
                case 1: Tap(VK_RIGHT, KEYEVENTF_EXTENDEDKEY); break;
                case 2: Tap(VK_LEFT, KEYEVENTF_EXTENDEDKEY); break;
                case 3: Tap(VK_VOLUME_UP, KEYEVENTF_EXTENDEDKEY); break;
                case 4: Tap(VK_VOLUME_DOWN, KEYEVENTF_EXTENDEDKEY); break;
                case 5:
                    Send(new List<INPUT>
                    {
                        Key(VK_MENU, false), Key(VK_TAB, false),
                        Key(VK_TAB, true), Key(VK_MENU, true),
                    });
                    break;
                case 6: Tap(VK_RETURN); break;
                case 7: Tap(VK_BACK); break;
            }
        }
    }

    public void TypeText(string text)
    {
        lock (_sync)
        {
            var inputs = new List<INPUT>(text.Length * 2);
            foreach (char c in text)
            {
                ushort vk = c switch { '\n' => VK_RETURN, '\t' => VK_TAB, '\b' => VK_BACK, _ => (ushort)0 };
                if (vk != 0)
                {
                    inputs.Add(Key(vk, false));
                    inputs.Add(Key(vk, true));
                }
                else if (!char.IsControl(c))
                {
                    inputs.Add(Unicode(c, false));
                    inputs.Add(Unicode(c, true));
                }
            }
            Send(inputs);
        }
    }

    public void ReleaseAll()
    {
        lock (_sync)
        {
            var inputs = new List<INPUT>(3);
            AddButtonChanges(inputs, 0);
            Send(inputs);
        }
    }

    private void AddButtonChanges(List<INPUT> inputs, byte next)
    {
        int changed = _buttons ^ next;
        if ((changed & ButtonLeft) != 0)
            inputs.Add(Mouse((next & ButtonLeft) != 0 ? MOUSEEVENTF_LEFTDOWN : MOUSEEVENTF_LEFTUP, 0, 0, 0));
        if ((changed & ButtonRight) != 0)
            inputs.Add(Mouse((next & ButtonRight) != 0 ? MOUSEEVENTF_RIGHTDOWN : MOUSEEVENTF_RIGHTUP, 0, 0, 0));
        if ((changed & ButtonMiddle) != 0)
            inputs.Add(Mouse((next & ButtonMiddle) != 0 ? MOUSEEVENTF_MIDDLEDOWN : MOUSEEVENTF_MIDDLEUP, 0, 0, 0));
        _buttons = next;
    }

    private static void Tap(ushort vk, uint flags = 0) =>
        Send(new List<INPUT> { Key(vk, false, flags), Key(vk, true, flags) });

    private static INPUT Mouse(uint flags, int dx, int dy, int data) => new()
    {
        type = INPUT_MOUSE,
        u = new InputUnion
        {
            mi = new MOUSEINPUT { dx = dx, dy = dy, mouseData = unchecked((uint)data), dwFlags = flags },
        },
    };

    private static INPUT Key(ushort vk, bool up, uint flags = 0) => new()
    {
        type = INPUT_KEYBOARD,
        u = new InputUnion { ki = new KEYBDINPUT { wVk = vk, dwFlags = flags | (up ? KEYEVENTF_KEYUP : 0) } },
    };

    private static INPUT Unicode(char c, bool up) => new()
    {
        type = INPUT_KEYBOARD,
        u = new InputUnion { ki = new KEYBDINPUT { wScan = c, dwFlags = KEYEVENTF_UNICODE | (up ? KEYEVENTF_KEYUP : 0) } },
    };

    private static void Send(List<INPUT> inputs)
    {
        if (inputs.Count == 0) return;
        _ = SendInput((uint)inputs.Count, inputs.ToArray(), Marshal.SizeOf<INPUT>());
    }

    [DllImport("user32.dll", SetLastError = true)]
    private static extern uint SendInput(uint nInputs, INPUT[] pInputs, int cbSize);

    [StructLayout(LayoutKind.Sequential)]
    private struct INPUT
    {
        public uint type;
        public InputUnion u;
    }

    [StructLayout(LayoutKind.Explicit)]
    private struct InputUnion
    {
        [FieldOffset(0)] public MOUSEINPUT mi;
        [FieldOffset(0)] public KEYBDINPUT ki;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct MOUSEINPUT
    {
        public int dx;
        public int dy;
        public uint mouseData;
        public uint dwFlags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct KEYBDINPUT
    {
        public ushort wVk;
        public ushort wScan;
        public uint dwFlags;
        public uint time;
        public IntPtr dwExtraInfo;
    }
}
