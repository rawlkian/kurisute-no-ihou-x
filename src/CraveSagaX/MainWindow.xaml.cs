using System.ComponentModel;
using System.IO;
using System.Text.Json;
using System.Text.RegularExpressions;
using System.Windows;
using System.Windows.Input;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.Wpf;
using Wpf.Ui.Appearance;
using Wpf.Ui.Controls;

namespace CraveSagaX;

public partial class MainWindow : FluentWindow
{
    private const double GameDesignWidth = 375.0;

    private ShellSettings _settings;
    private WebView2? _webView;
    private string? _scriptId;
    private readonly Dictionary<string, string> _gameDocRequests = new();
    private long _retryWindowStart;
    private int _retryCount;
    private bool _noticeShown;
    private bool _noticeOpen;
    private bool _fillStage = true;
    private bool _landscape;
    private double _landscapeAspect = 16.0 / 9.0;
    private bool _portraitBoundsSaved;
    private double _portraitLeft;
    private double _portraitTop;
    private double _portraitWidth;
    private double _portraitHeight;
    private double _portraitMinWidth;
    private double _portraitMinHeight;

    public MainWindow()
    {
        _settings = ShellSettings.Load();
        InitializeComponent();
        SystemThemeWatcher.Watch(this);

        try
        {
            var icon = new BitmapImage(new Uri(Path.Combine(AppContext.BaseDirectory, "Assets", "app_icon.png")));
            Icon = icon;
            TitleIcon.Source = icon;
        }
        catch
        {
        }

        SettingsButton.Click += (_, _) => OpenSettings();
        Loaded += async (_, _) => await RebuildWebViewAsync();
    }

    private static string UserDataFolder()
    {
        string path = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "CraveSagaX", "WebView2");
        Directory.CreateDirectory(path);
        return path;
    }

    private async Task RebuildWebViewAsync()
    {
        ShowBusy("正在加载…");
        try
        {
            ExitLandscape();
            if (_webView != null)
            {
                WebHost.Children.Remove(_webView);
                _webView.Dispose();
                _webView = null;
            }

            _gameDocRequests.Clear();
            var options = new CoreWebView2EnvironmentOptions
            {
                AdditionalBrowserArguments = _settings.ProxyArguments()
            };
            CoreWebView2Environment environment = await CoreWebView2Environment.CreateAsync(null, UserDataFolder(), options);
            var view = new WebView2
            {
                DefaultBackgroundColor = System.Drawing.Color.Black
            };
            _webView = view;
            WebHost.Children.Add(view);
            await view.EnsureCoreWebView2Async(environment);

            CoreWebView2 core = view.CoreWebView2;
            core.Settings.IsStatusBarEnabled = false;
            core.Settings.AreDefaultContextMenusEnabled = false;
            core.Settings.IsSwipeNavigationEnabled = false;
            core.Settings.IsZoomControlEnabled = false;
            core.Settings.IsGeneralAutofillEnabled = true;
            core.Settings.IsPasswordAutosaveEnabled = true;
            core.NavigationStarting += OnNavigationStarting;
            core.NavigationCompleted += OnNavigationCompleted;
            core.NewWindowRequested += OnNewWindowRequested;
            core.ProcessFailed += OnProcessFailed;
            core.WebMessageReceived += OnWebMessageReceived;
            core.GetDevToolsProtocolEventReceiver("Network.loadingFailed").DevToolsProtocolEventReceived += OnGameDocumentFailed;
            core.GetDevToolsProtocolEventReceiver("Network.requestWillBeSent").DevToolsProtocolEventReceived += OnRequestWillBeSent;

            await core.CallDevToolsProtocolMethodAsync("Network.enable", "{}");
            await InstallScriptAsync(core);
            ApplyZoom();
            core.Navigate(ShellSettings.NormalizeUrl(_settings.Url));
        }
        catch (Exception ex)
        {
            ShowBusy("加载失败");
            _ = ShowNoticeAsync("无法启动浏览器", "WebView2 初始化失败：" + ex.Message + "\n请确认已安装 Microsoft Edge WebView2 Runtime。", null);
        }
    }

    private async Task InstallScriptAsync(CoreWebView2 core)
    {
        if (_scriptId != null)
        {
            try
            {
                core.RemoveScriptToExecuteOnDocumentCreated(_scriptId);
            }
            catch
            {
            }
            _scriptId = null;
        }

        string chromeVersion = "131.0.0.0";
        Match match = Regex.Match(core.Settings.UserAgent ?? "", "Chrome/([0-9.]+)");
        if (match.Success)
        {
            chromeVersion = match.Groups[1].Value;
        }

        string config = JsonSerializer.Serialize(new
        {
            host = ShellSettings.HostOf(_settings.Url),
            crop = _settings.Crop,
            cropAll = _settings.CropAll,
            selector = _settings.Selector ?? "",
            vpWidth = 0,
            chromeVer = chromeVersion,
            cropDelayMs = 1800,
            dpr = 0,
            auto = _settings.AutoCrop
        });

        string script = "(function(){window.__dmmShellNative=window.__dmmShellNative||{};window.__dmmShellNative.getConfig=function(){return JSON.stringify("
            + config + ");};})();\n" + ReadShellJs();
        _scriptId = await core.AddScriptToExecuteOnDocumentCreatedAsync(script);
    }

    private static string ReadShellJs()
    {
        using Stream? stream = typeof(MainWindow).Assembly.GetManifestResourceStream("shell.js");
        if (stream == null)
        {
            return "";
        }
        using var reader = new StreamReader(stream);
        return reader.ReadToEnd();
    }

    private static bool IsGameDocument(string url)
    {
        try
        {
            var uri = new Uri(url);
            string host = uri.Host;
            return (host.EndsWith(".cloudfront.net", StringComparison.OrdinalIgnoreCase) ||
                    host.EndsWith(".crave-saga.net", StringComparison.OrdinalIgnoreCase))
                && uri.AbsolutePath.EndsWith(".html", StringComparison.OrdinalIgnoreCase);
        }
        catch
        {
            return false;
        }
    }

    private void OnRequestWillBeSent(object? sender, CoreWebView2DevToolsProtocolEventReceivedEventArgs e)
    {
        try
        {
            using JsonDocument document = JsonDocument.Parse(e.ParameterObjectAsJson);
            JsonElement root = document.RootElement;
            if (!root.TryGetProperty("request", out JsonElement request) ||
                !request.TryGetProperty("url", out JsonElement urlElement))
            {
                return;
            }

            string? url = urlElement.GetString();
            if (url == null || !IsGameDocument(url))
            {
                return;
            }

            string? requestId = root.TryGetProperty("requestId", out JsonElement idElement) ? idElement.GetString() : null;
            if (requestId != null)
            {
                if (_gameDocRequests.Count > 2000)
                {
                    _gameDocRequests.Clear();
                }
                _gameDocRequests[requestId] = url;
            }
        }
        catch
        {
        }
    }

    private void OnGameDocumentFailed(object? sender, CoreWebView2DevToolsProtocolEventReceivedEventArgs e)
    {
        try
        {
            using JsonDocument document = JsonDocument.Parse(e.ParameterObjectAsJson);
            JsonElement root = document.RootElement;
            string errorText = root.TryGetProperty("errorText", out JsonElement errorElement) ? errorElement.GetString() ?? "" : "";
            bool canceled = root.TryGetProperty("canceled", out JsonElement canceledElement) && canceledElement.ValueKind == JsonValueKind.True;
            if (errorText == "net::ERR_ABORTED" || canceled)
            {
                return;
            }

            string? requestId = root.TryGetProperty("requestId", out JsonElement idElement) ? idElement.GetString() : null;
            if (requestId != null && _gameDocRequests.Remove(requestId))
            {
                Dispatcher.BeginInvoke(() => ScheduleRetry());
            }
        }
        catch
        {
        }
    }

    private void ScheduleRetry()
    {
        long now = Environment.TickCount64;
        if (_retryWindowStart == 0 || now - _retryWindowStart > 90000)
        {
            _retryWindowStart = now;
            _retryCount = 0;
            _noticeShown = false;
        }

        if (_webView?.CoreWebView2 == null)
        {
            return;
        }

        if (_retryCount >= 3)
        {
            if (!_noticeShown)
            {
                _noticeShown = true;
                _ = ShowNetErrorAsync();
            }
            return;
        }

        _retryCount++;
        ShowBusy($"游戏加载中断，正在自动重试（{_retryCount}/3）…");
        var timer = new DispatcherTimer
        {
            Interval = TimeSpan.FromMilliseconds(2500 * _retryCount)
        };
        timer.Tick += (_, _) =>
        {
            timer.Stop();
            _webView?.CoreWebView2?.Reload();
        };
        timer.Start();
    }

    private Task ShowNetErrorAsync()
    {
        if (_noticeOpen)
        {
            return Task.CompletedTask;
        }

        _noticeOpen = true;
        try
        {
            var window = new NoticeWindow("无法连接游戏服务器", "游戏资源线路的连接被重置，通常是代理或网络线路不通。\n请切换代理节点后点「重试」。", "重试", () =>
            {
                _retryWindowStart = 0;
                _retryCount = 0;
                _noticeShown = false;
                _webView?.CoreWebView2?.Reload();
            })
            {
                Owner = this
            };
            window.ShowDialog();
        }
        finally
        {
            _noticeOpen = false;
        }
        return Task.CompletedTask;
    }

    private Task ShowNoticeAsync(string title, string message, Action? primary)
    {
        if (_noticeOpen)
        {
            return Task.CompletedTask;
        }

        _noticeOpen = true;
        try
        {
            var window = new NoticeWindow(title, message, "好", primary)
            {
                Owner = this
            };
            window.ShowDialog();
        }
        finally
        {
            _noticeOpen = false;
        }
        return Task.CompletedTask;
    }

    private void OnNavigationStarting(object? sender, CoreWebView2NavigationStartingEventArgs e)
    {
        ExitLandscape();
        _fillStage = ShellSettings.IsLoginPage(e.Uri) || e.Uri.StartsWith("about:", StringComparison.OrdinalIgnoreCase);
        ApplyStageSize();
        if (!e.Uri.StartsWith("https://", StringComparison.OrdinalIgnoreCase) &&
            !e.Uri.StartsWith("http://", StringComparison.OrdinalIgnoreCase) &&
            !e.Uri.StartsWith("about:", StringComparison.OrdinalIgnoreCase))
        {
            e.Cancel = true;
        }
    }

    private void OnNavigationCompleted(object? sender, CoreWebView2NavigationCompletedEventArgs e)
    {
        HideBusy();
        if (!e.IsSuccess && e.WebErrorStatus != CoreWebView2WebErrorStatus.OperationCanceled)
        {
            ShowBusy("页面加载失败：" + e.WebErrorStatus);
        }
    }

    private void OnNewWindowRequested(object? sender, CoreWebView2NewWindowRequestedEventArgs e)
    {
        string uri = e.Uri ?? "";
        e.Handled = true;
        if (uri.StartsWith("http://", StringComparison.OrdinalIgnoreCase) ||
            uri.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
        {
            _webView?.CoreWebView2?.Navigate(uri);
        }
    }

    private void OnProcessFailed(object? sender, CoreWebView2ProcessFailedEventArgs e)
    {
        if (e.ProcessFailedKind == CoreWebView2ProcessFailedKind.RenderProcessExited)
        {
            Dispatcher.BeginInvoke(() => _webView?.CoreWebView2?.Reload());
        }
    }

    private void OnWebMessageReceived(object? sender, CoreWebView2WebMessageReceivedEventArgs e)
    {
        try
        {
            using JsonDocument document = JsonDocument.Parse(e.WebMessageAsJson);
            JsonElement root = document.RootElement;
            if (root.ValueKind != JsonValueKind.Object ||
                !root.TryGetProperty("type", out JsonElement typeElement) ||
                typeElement.GetString() != "cs-orientation")
            {
                return;
            }

            string mode = root.TryGetProperty("mode", out JsonElement modeElement)
                ? modeElement.GetString() ?? ""
                : "";
            double aspect = 0;
            if (root.TryGetProperty("aspect", out JsonElement aspectElement) &&
                aspectElement.ValueKind == JsonValueKind.Number)
            {
                aspect = aspectElement.GetDouble();
            }
            Dispatcher.BeginInvoke(() => ApplyGameOrientation(mode, aspect));
        }
        catch
        {
        }
    }

    private void ApplyGameOrientation(string mode, double aspect)
    {
        bool landscape = string.Equals(mode, "landscape", StringComparison.OrdinalIgnoreCase);
        if (!landscape)
        {
            ExitLandscape();
            return;
        }

        if (double.IsNaN(aspect) || double.IsInfinity(aspect) || aspect < 1.05 || aspect > 3.0)
        {
            aspect = 1.0 / ShellSettings.ClampAspect(_settings.Aspect);
        }
        aspect = Math.Clamp(aspect, 1.05, 3.0);
        EnterLandscape(aspect);
    }

    private void EnterLandscape(double aspect)
    {
        if (_landscape)
        {
            if (Math.Abs(aspect - _landscapeAspect) > 0.01)
            {
                _landscapeAspect = aspect;
                ApplyStageSize();
            }
            return;
        }

        _landscape = true;
        _landscapeAspect = aspect;

        if (WindowState == WindowState.Normal)
        {
            double stageWidth = StageBox.Width > 0 ? StageBox.Width : StageHost.ActualWidth;
            double stageHeight = StageBox.Height > 0 ? StageBox.Height : StageHost.ActualHeight;
            if (stageWidth > 0 && stageHeight > 0)
            {
                _portraitLeft = Left;
                _portraitTop = Top;
                _portraitWidth = Width;
                _portraitHeight = Height;
                _portraitMinWidth = MinWidth;
                _portraitMinHeight = MinHeight;
                _portraitBoundsSaved = true;

                // Swap the portrait stage box into landscape while preserving
                // the window center and clamping to the current work area.
                double newStageWidth = stageHeight;
                double newStageHeight = newStageWidth / aspect;
                if (newStageHeight > stageWidth)
                {
                    newStageHeight = stageWidth;
                    newStageWidth = newStageHeight * aspect;
                }

                double chromeWidth = Math.Max(0, Width - StageHost.ActualWidth);
                double chromeHeight = Math.Max(0, Height - StageHost.ActualHeight);
                Rect workArea = SystemParameters.WorkArea;
                double windowWidth = Math.Min(newStageWidth + chromeWidth, workArea.Width);
                double windowHeight = Math.Min(newStageHeight + chromeHeight, workArea.Height);

                MinWidth = Math.Min(_portraitMinWidth, 160);
                MinHeight = Math.Min(_portraitMinHeight, 120);

                double centerX = Left + Width / 2;
                double centerY = Top + Height / 2;
                Left = Math.Clamp(centerX - windowWidth / 2, workArea.Left, Math.Max(workArea.Left, workArea.Right - windowWidth));
                Top = Math.Clamp(centerY - windowHeight / 2, workArea.Top, Math.Max(workArea.Top, workArea.Bottom - windowHeight));
                Width = windowWidth;
                Height = windowHeight;
            }
        }

        ApplyStageSize();
        ApplyZoom();
    }

    private void ExitLandscape()
    {
        if (!_landscape)
        {
            return;
        }

        _landscape = false;
        if (_portraitBoundsSaved)
        {
            if (WindowState != WindowState.Normal)
            {
                WindowState = WindowState.Normal;
            }
            MinWidth = _portraitMinWidth;
            MinHeight = _portraitMinHeight;
            Left = _portraitLeft;
            Top = _portraitTop;
            Width = _portraitWidth;
            Height = _portraitHeight;
            _portraitBoundsSaved = false;
        }

        ApplyStageSize();
        ApplyZoom();
    }

    private void OnStageHostSizeChanged(object sender, SizeChangedEventArgs e)
    {
        ApplyStageSize();
    }

    private void ApplyZoom()
    {
        if (_webView?.CoreWebView2 == null)
        {
            return;
        }

        double width = StageBox.Width > 0 ? StageBox.Width : StageHost.ActualWidth;
        double designWidth = _landscape ? GameDesignWidth * _landscapeAspect : GameDesignWidth;
        double zoom = _fillStage || width <= 0 ? 1.0 : width / designWidth;
        zoom = Math.Clamp(Math.Round(zoom, 4), 0.25, 5.0);
        try
        {
            _webView.ZoomFactor = zoom;
        }
        catch
        {
        }
    }

    private void ApplyStageSize()
    {
        double width = StageHost.ActualWidth;
        double height = StageHost.ActualHeight;
        if (width <= 0 || height <= 0)
        {
            return;
        }

        if (!_fillStage)
        {
            double aspect = _landscape ? _landscapeAspect : ShellSettings.ClampAspect(_settings.Aspect);
            if (width / height > aspect)
            {
                width = height * aspect;
            }
            else
            {
                height = width / aspect;
            }
        }

        StageBox.Width = Math.Floor(width);
        StageBox.Height = Math.Floor(height);
        ApplyZoom();
    }

    private void ShowBusy(string text)
    {
        BusyText.Text = text;
        BusyOverlay.Visibility = Visibility.Visible;
    }

    private void HideBusy()
    {
        BusyOverlay.Visibility = Visibility.Collapsed;
    }

    private async void OpenSettings()
    {
        var window = new SettingsWindow(_settings.Clone(), ClearCacheAsync)
        {
            Owner = this
        };
        if (window.ShowDialog() != true || window.Result == null)
        {
            return;
        }

        ShellSettings result = window.Result;
        bool proxyChanged = result.ProxySignature() != _settings.ProxySignature();
        bool urlChanged = ShellSettings.NormalizeUrl(result.Url) != ShellSettings.NormalizeUrl(_settings.Url);
        bool scriptChanged = result.Crop != _settings.Crop
            || result.CropAll != _settings.CropAll
            || result.AutoCrop != _settings.AutoCrop
            || (result.Selector ?? "") != (_settings.Selector ?? "");

        _settings = result;
        _settings.Save();
        ApplyStageSize();

        if (proxyChanged)
        {
            await RebuildWebViewAsync();
        }
        else if (_webView?.CoreWebView2 != null)
        {
            if (scriptChanged)
            {
                await InstallScriptAsync(_webView.CoreWebView2);
            }
            if (urlChanged)
            {
                _webView.CoreWebView2.Navigate(ShellSettings.NormalizeUrl(_settings.Url));
            }
            else if (scriptChanged)
            {
                _webView.CoreWebView2.Reload();
            }
        }
    }

    private async Task ClearCacheAsync()
    {
        CoreWebView2? core = _webView?.CoreWebView2;
        if (core == null)
        {
            return;
        }
        try
        {
            await core.Profile.ClearBrowsingDataAsync(CoreWebView2BrowsingDataKinds.CacheStorage | CoreWebView2BrowsingDataKinds.DiskCache);
        }
        catch
        {
        }
    }

    private void OnWindowKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.F1)
        {
            OpenSettings();
            e.Handled = true;
        }
        else if (e.Key == Key.F5)
        {
            _webView?.CoreWebView2?.Reload();
            e.Handled = true;
        }
    }

    private void OnWindowClosing(object? sender, CancelEventArgs e)
    {
        try
        {
            _webView?.Dispose();
        }
        catch
        {
        }
    }
}
