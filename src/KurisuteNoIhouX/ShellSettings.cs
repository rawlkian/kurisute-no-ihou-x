using System.IO;
using System.Text.Json;

namespace KurisuteNoIhouX;

public sealed class ShellSettings
{
    public const string DefaultUrl = "https://play.games.dmm.co.jp/game/charsapple_x_879635";

    public string Url { get; set; } = DefaultUrl;

    public double Aspect { get; set; } = 1.7777777777777777;

    public bool Crop { get; set; } = true;

    public bool CropAll { get; set; }

    public bool AutoCrop { get; set; } = true;

    public string Selector { get; set; } = "";

    public bool ProxyEnabled { get; set; } = true;

    public string ProxyType { get; set; } = "HTTP";

    public string ProxyHost { get; set; } = "127.0.0.1";

    public int ProxyPort { get; set; } = 7897;

    public string ProxyBypass { get; set; } = "";

    public string ProxyArguments()
    {
        if (!ProxyEnabled || string.IsNullOrWhiteSpace(ProxyHost) || ProxyPort <= 0)
        {
            return "";
        }

        string scheme = string.Equals(ProxyType, "SOCKS5", StringComparison.OrdinalIgnoreCase) ? "socks5" : "http";
        string arguments = $"--proxy-server=\"{scheme}://{ProxyHost.Trim()}:{ProxyPort}\"";
        if (!string.IsNullOrWhiteSpace(ProxyBypass))
        {
            arguments += $" --proxy-bypass-list=\"{ProxyBypass.Trim()}\"";
        }
        return arguments;
    }

    public string ProxySignature()
    {
        if (!ProxyEnabled)
        {
            return "off";
        }
        return $"{ProxyType}|{ProxyHost}|{ProxyPort}|{ProxyBypass}";
    }

    public ShellSettings Clone() => (ShellSettings)MemberwiseClone();

    private static string FilePath()
    {
        string dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "KurisuteNoIhouX");
        Directory.CreateDirectory(dir);
        return Path.Combine(dir, "settings.json");
    }

    public static ShellSettings Load()
    {
        try
        {
            string path = FilePath();
            if (File.Exists(path))
            {
                ShellSettings? settings = JsonSerializer.Deserialize<ShellSettings>(File.ReadAllText(path));
                if (settings != null)
                {
                    settings.Aspect = ClampAspect(settings.Aspect);
                    return settings;
                }
            }
        }
        catch
        {
        }
        return new ShellSettings();
    }

    public void Save()
    {
        try
        {
            File.WriteAllText(FilePath(), JsonSerializer.Serialize(this, new JsonSerializerOptions { WriteIndented = true }));
        }
        catch
        {
        }
    }

    public static double ClampAspect(double value)
    {
        return value is >= 0.5 and <= 4.0 ? value : 1.7777777777777777;
    }

    public static string NormalizeUrl(string? value)
    {
        string text = (value ?? "").Trim();
        if (text.Length == 0)
        {
            return DefaultUrl;
        }
        if (!text.StartsWith("http://", StringComparison.OrdinalIgnoreCase) &&
            !text.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
        {
            text = "https://" + text;
        }
        return text;
    }

    public static string HostOf(string url)
    {
        try
        {
            return new Uri(NormalizeUrl(url)).Host.ToLowerInvariant();
        }
        catch
        {
            return "";
        }
    }

    public static bool IsLoginPage(string? url)
    {
        string host = HostOf(url ?? "");
        return host is "accounts.dmm.co.jp" or "accounts.dmm.com" or "support.fanza.jp"
            || host.EndsWith(".accounts.dmm.co.jp", StringComparison.Ordinal);
    }
}
