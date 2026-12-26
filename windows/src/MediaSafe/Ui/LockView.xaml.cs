using System.Windows;
using System.Windows.Input;
using System.Windows.Threading;
using MediaSafe.Storage;

namespace MediaSafe.Ui;

public partial class LockView
{
    public LockView()
    {
        InitializeComponent();
        Loaded += (_, _) => Dispatcher.BeginInvoke(DispatcherPriority.Input, () => Secret.Focus());
        DataContextChanged += (_, change) =>
        {
            if (change.OldValue is LockModel old) old.Rejected -= OnRejected;
            if (change.NewValue is LockModel model) model.Rejected += OnRejected;
        };
    }

    private void OnRejected()
    {
        Secret.Clear();
        // Пока пароль проверялся, поле было выключено.
        Dispatcher.BeginInvoke(DispatcherPriority.Input, () => Secret.Focus());
    }

    private void OnKey(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.Enter) Open();
    }

    private void OnOpen(object sender, RoutedEventArgs e) => Open();

    private void Open() => ((LockModel)DataContext).Unlock(Secret.Password).Watch("Пароль архива");
}
