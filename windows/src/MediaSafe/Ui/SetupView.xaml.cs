using System.ComponentModel;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Threading;
using MediaSafe.Storage;

namespace MediaSafe.Ui;

public partial class SetupView
{
    private bool typing;

    public SetupView()
    {
        InitializeComponent();
        DataObject.AddPastingHandler(HashBox, OnPaste);
        DataObject.AddPastingHandler(IdBox, OnPaste);
        DataContextChanged += (_, change) =>
        {
            if (change.OldValue is SetupModel old) old.PropertyChanged -= OnModelChanged;
            if (change.NewValue is not SetupModel model) return;
            model.PropertyChanged += OnModelChanged;
            ShowStep(model);
            ShowHash(model.ApiHash);
        };
        Unloaded += (_, _) =>
        {
            if (DataContext is SetupModel model) model.PropertyChanged -= OnModelChanged;
        };
    }

    private SetupModel Model => (SetupModel)DataContext;

    private void OnModelChanged(object? sender, PropertyChangedEventArgs change)
    {
        if (change.PropertyName == nameof(SetupModel.Step)) ShowStep(Model);
        if (change.PropertyName == nameof(SetupModel.ApiHash)) ShowHash(Model.ApiHash);
    }

    private void ShowStep(SetupModel model)
    {
        CodePanel.Visibility = model.Step is SetupStep.Code or SetupStep.EmailCode ? Visibility.Visible : Visibility.Collapsed;
        foreach (var secret in new[] { PasswordBox, NewSecret, NewSecretAgain, OldSecret }) secret.Clear();
        foreach (var (bar, number) in new[] { (Bar1, 1), (Bar2, 2), (Bar3, 3), (Bar4, 4) })
            bar.SetResourceReference(Border.BackgroundProperty, number < model.Stage ? "BarDone" : number == model.Stage ? "BarNow" : "BarAhead");
        // Поле нового шага станет видимым чуть позже, тогда в него и ставим курсор.
        Dispatcher.BeginInvoke(DispatcherPriority.Input, FocusFirstField);
    }

    private void FocusFirstField()
    {
        if (FirstField(this) is not { } field) return;
        field.Focus();
        if (field is TextBox text) text.CaretIndex = text.Text.Length;
    }

    private static Control? FirstField(DependencyObject place)
    {
        for (var i = 0; i < VisualTreeHelper.GetChildrenCount(place); i++)
        {
            var child = VisualTreeHelper.GetChild(place, i);
            if (child is UIElement { IsVisible: false }) continue;
            if (child is TextBox or System.Windows.Controls.PasswordBox) return (Control)child;
            if (FirstField(child) is { } inner) return inner;
        }
        return null;
    }

    /// <summary>Показывает набранный api_hash по четыре знака и не теряет место курсора.</summary>
    private void OnHashChanged(object sender, TextChangedEventArgs e)
    {
        if (typing) return;
        var before = Messages.CleanHash(HashBox.Text[..HashBox.CaretIndex]).Length;
        var hash = Messages.CleanHash(HashBox.Text);
        Model.ApiHash = hash;
        ShowHash(hash);
        HashBox.CaretIndex = Math.Min(HashBox.Text.Length, before + Math.Max(0, before - 1) / 4);
    }

    private void ShowHash(string hash)
    {
        var text = Messages.SplitHash(hash);
        if (HashBox.Text == text) return;
        typing = true;
        HashBox.Text = text;
        HashBox.CaretIndex = text.Length;
        typing = false;
    }

    private void OnPaste(object sender, DataObjectPastingEventArgs e)
    {
        if (e.DataObject.GetData(DataFormats.UnicodeText) is string text && Model.TryPaste(text)) e.CancelCommand();
    }

    private void OnPasswordKey(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.Enter) SendPassword();
    }

    private void OnPasswordClick(object sender, RoutedEventArgs e) => SendPassword();

    private void SendPassword() => Model.SendPassword(PasswordBox.Password).Watch("Облачный пароль");

    private void OnNewArchive(object sender, RoutedEventArgs e) => CreateArchive();

    private void OnNewArchiveKey(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.Enter) CreateArchive();
    }

    private void CreateArchive() => Model.CreateArchive(NewSecret.Password, NewSecretAgain.Password).Watch("Новый архив");

    private void OnOldArchive(object sender, RoutedEventArgs e) => OpenArchive();

    private void OnOldArchiveKey(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.Enter) OpenArchive();
    }

    private void OpenArchive() => Model.OpenArchive(OldSecret.Password).Watch("Прежний архив");

    private void OnKeyDragOver(object sender, DragEventArgs e)
    {
        e.Effects = e.Data.GetDataPresent(DataFormats.FileDrop) ? DragDropEffects.Copy : DragDropEffects.None;
        e.Handled = true;
    }

    private void OnKeyDrop(object sender, DragEventArgs e)
    {
        if (e.Data.GetData(DataFormats.FileDrop) is string[] { Length: > 0 } files) Model.TakeKeyFile(files[0]).Watch("Ключ восстановления");
    }
}
