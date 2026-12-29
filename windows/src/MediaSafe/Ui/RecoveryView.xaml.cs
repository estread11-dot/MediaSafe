using System.Windows;
using System.Windows.Input;
using MediaSafe.Storage;

namespace MediaSafe.Ui;

public partial class RecoveryView
{
    public RecoveryView() => InitializeComponent();

    private void OnKey(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.Enter) Save();
    }

    private void OnSave(object sender, RoutedEventArgs e) => Save();

    private void Save() => ((RecoveryModel)DataContext).Save(Secret.Password).Watch("Ключ восстановления");
}
