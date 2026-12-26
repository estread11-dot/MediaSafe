using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;

namespace MediaSafe.Ui;

/// <summary>Экран замка. Пока архив заперт, в окне нет ни миниатюр, ни названий.</summary>
public sealed partial class LockModel(Engine engine, Action<DialogModel> ask) : ObservableObject
{
    [ObservableProperty, NotifyPropertyChangedFor(nameof(IsFree))] private bool isBusy;
    [ObservableProperty] private string error = "";
    [ObservableProperty] private string note = "";

    public bool IsFree => !IsBusy;

    /// <summary>Пароль не подошёл: поле надо очистить.</summary>
    public event Action? Rejected;

    public void Refresh()
    {
        var waiting = engine.Outbox.Items.Length;
        Note = waiting == 0 ? "" : engine.Uploader.View.Phase == Work.UploadPhase.SignedOut
            ? $"Ждёт отправки: {Words.Files(waiting)}. Чтобы они ушли, откройте архив и войдите в Telegram."
            : $"Отправка идёт и при запертом архиве. Осталось: {Words.Files(waiting)}.";
        if (engine.Folders.Waiting is > 0 and var here) Note = $"{Note}\nВ папках {Words.Form(here, "ждёт", "ждут", "ждут")} {Words.Files(here)}. Они зашифруются, когда вы откроете архив.".Trim();
    }

    public async Task Unlock(string password)
    {
        if (IsBusy || password.Length == 0) return;
        (IsBusy, Error) = (true, "");
        try
        {
            // Проверка пароля нарочно небыстрая: так его труднее подобрать.
            if (await Task.Run(() => engine.Keys.Unlock(password))) return;
            Error = "Пароль не подошёл.";
            Rejected?.Invoke();
        }
        finally
        {
            IsBusy = false;
        }
    }

    [RelayCommand]
    private void Forgot() => ask(new QuestionModel("Забыли пароль?",
        "Пароль не хранится нигде, поэтому восстановить его не может никто.\n\n"
        + "Если архив есть и на другом устройстве, откройте его там и сохраните новый ключ восстановления. Потом нажмите «Отвязать архив» и начните на этом компьютере заново с этим ключом.\n\n"
        + "Файлы в Telegram никуда не денутся, но без ключа и пароля их не откроет никто, даже вы.",
        "Отвязать архив", () =>
        {
            engine.Keys.SetAside();
            return Task.CompletedTask;
        }, dangerous: true));
}
