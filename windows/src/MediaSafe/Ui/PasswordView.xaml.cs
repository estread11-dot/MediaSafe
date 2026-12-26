using System.Windows;
using System.Windows.Input;
using MediaSafe.Storage;

namespace MediaSafe.Ui;

public partial class PasswordView
{
    public PasswordView() => InitializeComponent();

    private void OnKey(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.Enter) Change();
    }

    private void OnChange(object sender, RoutedEventArgs e) => Change();

    private void Change() => ((PasswordModel)DataContext).Change(Old.Password, Next.Password, Again.Password).Watch("Смена пароля");
}
