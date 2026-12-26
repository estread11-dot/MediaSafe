using System.Windows;
using System.Windows.Input;
using MediaSafe.Storage;

namespace MediaSafe.Ui;

public partial class RecoveryView
{
    public RecoveryView() => InitializeComponent();

    private void OnKey(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.Enter) Open();
    }

    private void OnShow(object sender, RoutedEventArgs e) => Open();

    private void Open() => ((RecoveryModel)DataContext).Show(Secret.Password).Watch("Ключ восстановления");
}
