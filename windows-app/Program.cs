using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace NexusTouchpadPC;

internal static class Program
{
    [STAThread]
    private static void Main()
    {
        using var mutex = new Mutex(true, @"Local\NexusTouchpadPC.SingleInstance", out bool isFirst);
        if (!isFirst)
        {
            MessageBox.Show("NexusTouchpad is already running. Check the system tray.",
                "NexusTouchpad", MessageBoxButtons.OK, MessageBoxIcon.Information);
            return;
        }

        Application.SetHighDpiMode(HighDpiMode.SystemAware);
        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);
        Application.Run(new MainForm(AppConfig.Load()));
    }
}

/// <summary>Persistent settings in %AppData%\NexusTouchpad\config.json. The PIN is never saved.</summary>
internal sealed class AppConfig
{
    [JsonPropertyName("appId")]
    public string AppId { get; set; } = "";

    [JsonPropertyName("darkMode")]
    public bool DarkMode { get; set; } = true;

    private static string FilePath => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
        "NexusTouchpad", "config.json");

    public static AppConfig Load()
    {
        AppConfig? config = null;
        try
        {
            if (File.Exists(FilePath))
                config = JsonSerializer.Deserialize<AppConfig>(File.ReadAllText(FilePath));
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or JsonException)
        {
            // Unreadable or corrupt config: start fresh.
        }

        config ??= new AppConfig();
        if (config.AppId is not { Length: 6 } || !config.AppId.All(char.IsAsciiDigit))
        {
            config.AppId = NewAppId();
            config.Save();
        }
        return config;
    }

    public void Save()
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(FilePath)!);
            File.WriteAllText(FilePath, JsonSerializer.Serialize(this));
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            // Non-fatal: settings simply will not persist.
        }
    }

    public static string NewAppId() => RandomNumberGenerator.GetInt32(100000, 1000000).ToString();

    public static string NewPin() => RandomNumberGenerator.GetInt32(1000, 10000).ToString();
}
