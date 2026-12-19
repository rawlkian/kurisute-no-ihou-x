using System.Globalization;
using System.Windows;
using Wpf.Ui.Controls;

namespace CraveSagaX;

public partial class SettingsWindow : FluentWindow
{
    private readonly ShellSettings _draft;
    private readonly Func<Task> _clearCache;

    public ShellSettings? Result { get; private set; }

    public SettingsWindow(ShellSettings draft, Func<Task> clearCache)
    {
        _draft = draft;
        _clearCache = clearCache;
        InitializeComponent();

        UrlBox.Text = draft.Url;
        AspectBox.Text = draft.Aspect.ToString("0.####", CultureInfo.InvariantCulture);
        SelectorBox.Text = draft.Selector ?? "";
        CropSwitch.IsChecked = draft.Crop;
        CropAllSwitch.IsChecked = draft.CropAll;
        AutoCropSwitch.IsChecked = draft.AutoCrop;
        ProxySwitch.IsChecked = draft.ProxyEnabled;
        ProxyTypeBox.SelectedIndex = string.Equals(draft.ProxyType, "SOCKS5", StringComparison.OrdinalIgnoreCase) ? 1 : 0;
        ProxyHostBox.Text = draft.ProxyHost;
        ProxyPortBox.Text = draft.ProxyPort.ToString();
        ProxyBypassBox.Text = draft.ProxyBypass;
        UpdateProxyFieldsEnabled();
    }

    private void OnProxyToggled(object sender, RoutedEventArgs e)
    {
        UpdateProxyFieldsEnabled();
    }

    private void UpdateProxyFieldsEnabled()
    {
        bool enabled = ProxySwitch.IsChecked == true;
        ProxyTypeBox.IsEnabled = enabled;
        ProxyHostBox.IsEnabled = enabled;
        ProxyPortBox.IsEnabled = enabled;
        ProxyBypassBox.IsEnabled = enabled;
    }

    private void OnPreset916(object sender, RoutedEventArgs e)
    {
        AspectBox.Text = "0.5625";
    }

    private void OnPreset34(object sender, RoutedEventArgs e)
    {
        AspectBox.Text = "0.75";
    }

    private void OnPreset920(object sender, RoutedEventArgs e)
    {
        AspectBox.Text = "0.4615";
    }

    private async void OnClearCache(object sender, RoutedEventArgs e)
    {
        ClearCacheButton.IsEnabled = false;
        object original = ClearCacheButton.Content;
        ClearCacheButton.Content = "正在清理…";
        try
        {
            await _clearCache();
            ClearCacheButton.Content = "已清理";
        }
        catch
        {
            ClearCacheButton.Content = "清理失败";
        }

        await Task.Delay(1400);
        ClearCacheButton.Content = original;
        ClearCacheButton.IsEnabled = true;
    }

    private void OnSave(object sender, RoutedEventArgs e)
    {
        string url = ShellSettings.NormalizeUrl(UrlBox.Text);
        if (!url.StartsWith("https://", StringComparison.OrdinalIgnoreCase) &&
            !url.StartsWith("http://", StringComparison.OrdinalIgnoreCase))
        {
            ShowError("URL 需要是 http(s) 地址。");
            return;
        }

        double aspect = double.TryParse(AspectBox.Text, NumberStyles.Float, CultureInfo.InvariantCulture, out double parsedAspect)
            ? parsedAspect
            : ShellSettings.DefaultAspect;
        int.TryParse(ProxyPortBox.Text.Trim(), out int port);
        string host = (ProxyHostBox.Text ?? "").Trim();
        bool proxyEnabled = ProxySwitch.IsChecked == true;
        if (proxyEnabled && (host.Length == 0 || port < 1 || port > 65535))
        {
            ShowError("启用代理时需要填写服务器地址和 1–65535 的端口。");
            return;
        }

        _draft.Url = url;
        _draft.Aspect = ShellSettings.ClampAspect(aspect);
        _draft.Selector = (SelectorBox.Text ?? "").Trim();
        _draft.Crop = CropSwitch.IsChecked == true;
        _draft.CropAll = CropAllSwitch.IsChecked == true;
        _draft.AutoCrop = AutoCropSwitch.IsChecked == true;
        _draft.ProxyEnabled = proxyEnabled;
        _draft.ProxyType = ProxyTypeBox.SelectedIndex == 1 ? "SOCKS5" : "HTTP";
        _draft.ProxyHost = host;
        _draft.ProxyPort = port;
        _draft.ProxyBypass = (ProxyBypassBox.Text ?? "").Trim();

        Result = _draft;
        DialogResult = true;
    }

    private void OnCancel(object sender, RoutedEventArgs e)
    {
        DialogResult = false;
    }

    private void ShowError(string message)
    {
        ErrorText.Text = message;
        ErrorText.Visibility = Visibility.Visible;
    }
}
