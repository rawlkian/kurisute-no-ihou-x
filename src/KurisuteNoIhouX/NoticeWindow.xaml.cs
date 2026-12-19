using System.Windows;
using Wpf.Ui.Controls;

namespace KurisuteNoIhouX;

public partial class NoticeWindow : FluentWindow
{
    private readonly Action? _primaryAction;

    public NoticeWindow(string title, string message, string primaryText, Action? primaryAction)
    {
        _primaryAction = primaryAction;
        InitializeComponent();
        Title = title;
        TitleText.Text = title;
        MessageText.Text = message;
        PrimaryButton.Content = primaryText;
        if (primaryAction == null)
        {
            PrimaryButton.Visibility = Visibility.Collapsed;
        }
    }

    private void OnPrimary(object sender, RoutedEventArgs e)
    {
        _primaryAction?.Invoke();
        Close();
    }

    private void OnClose(object sender, RoutedEventArgs e)
    {
        Close();
    }
}
