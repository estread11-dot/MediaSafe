using System.Windows.Threading;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MediaSafe.Crypto;
using MediaSafe.Storage;
using MediaSafe.Telegram;

namespace MediaSafe.Ui;

public enum SetupStep { Loading, Keys, Phone, Code, Email, EmailCode, Password, OfficialApp, Archive, NewArchive, OldArchive, SaveKey, Group }

/// <summary>Первый запуск: ключи Telegram, вход, пароль архива, группа. Каждый шаг нужен один раз.</summary>
public sealed partial class SetupModel : DialogModel
{
    private readonly Engine engine;
    private readonly Action<DialogModel> ask;
    private readonly Dispatcher dispatcher = Dispatcher.CurrentDispatcher;

    [ObservableProperty, NotifyPropertyChangedFor(nameof(Heading), nameof(Stage), nameof(HasSecrets))] private SetupStep step;
    [ObservableProperty] private string apiId = "";
    [ObservableProperty, NotifyPropertyChangedFor(nameof(HashCount))] private string apiHash = "";
    [ObservableProperty] private string phone = "+";
    [ObservableProperty] private string code = "";
    [ObservableProperty] private string email = "";
    [ObservableProperty] private string codeHint = "";
    [ObservableProperty] private string passwordHint = "";
    [ObservableProperty] private string officialAppText = "";
    [ObservableProperty, NotifyPropertyChangedFor(nameof(KeyFileText))] private string keyFile = "";

    /// <summary>Ключ восстановления, который только что создан или выбран. Без пароля он бесполезен.</summary>
    private string recovery = "";

    public SetupModel(Engine engine, Action<DialogModel> ask)
    {
        (this.engine, this.ask) = (engine, ask);
        Picker = new PickerModel(engine);
        Picker.Added += _ => Finished?.Invoke();
        engine.Account.State.Changed += OnState;
        Show(engine.Account.State.Value);
    }

    /// <summary>Настройка закончена, можно открывать главное окно.</summary>
    public event Action? Finished;

    public PickerModel Picker { get; }

    /// <summary>Какая из четырёх полосок вверху сейчас в работе.</summary>
    public int Stage => Step switch
    {
        SetupStep.Loading or SetupStep.Keys => 1,
        SetupStep.Archive or SetupStep.NewArchive or SetupStep.OldArchive or SetupStep.SaveKey => 3,
        SetupStep.Group => 4,
        _ => 2,
    };

    public string Heading => Step switch
    {
        SetupStep.Loading => "Соединяюсь с Telegram",
        _ => Stage switch
        {
            1 => "Шаг 1 из 4. Ключи Telegram",
            2 => "Шаг 2 из 4. Вход в аккаунт",
            3 => "Шаг 3 из 4. Архив и пароль",
            _ => "Шаг 4 из 4. Группа",
        },
    };

    public override bool HasSecrets => Step is SetupStep.Keys or SetupStep.Code or SetupStep.EmailCode or SetupStep.Password or SetupStep.NewArchive or SetupStep.OldArchive;

    public string KeyFileText => KeyFile.Length > 0 ? KeyFile : "Выбрать файл с ключом";

    public string HashCount => ApiHash.Length switch
    {
        0 => "Нужны 32 знака: цифры и буквы a, b, c, d, e, f.",
        Messages.HashLength => "Набраны все 32 знака. Сверьте их ещё раз.",
        var count => $"Набрано {count} из 32. Бывают только цифры и буквы a, b, c, d, e, f.",
    };

    public void Dispose() => engine.Account.State.Changed -= OnState;

    private void OnState(SignIn state) => dispatcher.BeginInvoke(() => Show(state));

    private void Show(SignIn state)
    {
        Error = "";
        switch (state)
        {
            case SignIn.Loading:
                Step = SetupStep.Loading;
                break;
            case SignIn.NeedKeys keys:
                Step = SetupStep.Keys;
                if (keys.Refusal is { } refusal) Error = Messages.SignIn(refusal);
                break;
            case SignIn.NeedPhone:
                Step = SetupStep.Phone;
                break;
            case SignIn.NeedCode sent:
                Code = "";
                CodeHint = sent.SentTo switch
                {
                    CodeSentTo.TelegramApp => "Telegram прислал код в само приложение Telegram, в чат «Telegram». Откройте его на телефоне.",
                    CodeSentTo.Sms => "Код придёт по SMS.",
                    CodeSentTo.Call => "Telegram позвонит вам. Код продиктуют, или им будут последние цифры номера, с которого звонят.",
                    _ => "Telegram отправил вам код.",
                };
                Step = SetupStep.Code;
                break;
            case SignIn.NeedEmail:
                Step = SetupStep.Email;
                break;
            case SignIn.NeedEmailCode letter:
                Code = "";
                CodeHint = $"Код отправлен на почту {letter.Email}.";
                Step = SetupStep.EmailCode;
                break;
            case SignIn.NeedPassword secret:
                PasswordHint = secret.Hint.Length > 0 ? $"Ваша подсказка: {secret.Hint}" : "";
                Step = SetupStep.Password;
                break;
            case SignIn.NeedOfficialApp app:
                OfficialAppText = app.NotRegistered
                    ? "На этот номер ещё нет аккаунта Telegram. Сначала зарегистрируйтесь в приложении Telegram, а потом войдите здесь."
                    : "Для этого номера Telegram просит оформить подписку в своём приложении. Сделайте это там, а потом войдите здесь.";
                Step = SetupStep.OfficialApp;
                break;
            // Пока пользователь занят паролем или группой, перемены связи его не касаются.
            case SignIn.Ready when Step < SetupStep.Archive:
                (Code, ApiHash) = ("", "");
                if (engine.Keys.State == LockState.Empty) Step = SetupStep.Archive;
                else NextAfterArchive();
                break;
        }
    }

    private void NextAfterArchive()
    {
        if (!engine.Catalog.All.IsEmpty)
        {
            Finished?.Invoke();
            return;
        }
        Step = SetupStep.Group;
        Picker.Load().Watch("Список групп");
    }

    /// <summary>Вставлен текст со страницы my.telegram.org: сами находим в нём ключи.</summary>
    public bool TryPaste(string text)
    {
        var (id, hash) = Messages.FindKeys(text);
        if (hash is null) return false;
        ApiHash = hash;
        if (id is not null) ApiId = id;
        return true;
    }

    [RelayCommand]
    private async Task UseKeys()
    {
        var digits = new string([.. ApiId.Where(char.IsAsciiDigit)]);
        if (!int.TryParse(digits, out var number) || number <= 0) Error = "api_id — это несколько цифр. Проверьте его.";
        else if (ApiHash.Length != Messages.HashLength) Error = $"В api_hash должно быть {Messages.HashLength} знака, а набрано {ApiHash.Length}.";
        else await SignInStep(() => engine.Account.UseKeys(number, ApiHash));
    }

    [RelayCommand]
    private void ChangeKeys()
    {
        var known = engine.Secrets.Current;
        (ApiId, ApiHash) = (known.ApiId == 0 ? "" : known.ApiId.ToString(), "");
        Error = "";
        Step = SetupStep.Keys;
    }

    [RelayCommand]
    private Task SendPhone()
    {
        var number = "+" + new string([.. Phone.Where(char.IsAsciiDigit)]);
        return number.Length < 8 ? Complain("Напишите номер целиком, с кодом страны.") : SignInStep(() => engine.Account.SendPhone(number));
    }

    [RelayCommand]
    private Task SendCode() => Code.Trim().Length == 0 ? Complain("Введите код.")
        : SignInStep(() => Step == SetupStep.EmailCode ? engine.Account.SendEmailCode(Code.Trim()) : engine.Account.SendCode(Code.Trim()));

    [RelayCommand]
    private Task Resend() => SignInStep(engine.Account.ResendCode);

    [RelayCommand]
    private Task SendEmail() => SignInStep(() => engine.Account.SendEmail(Email.Trim()));

    public Task SendPassword(string password) => password.Length == 0 ? Complain("Введите пароль.") : SignInStep(() => engine.Account.SendPassword(password));

    [RelayCommand]
    private Task OtherNumber() => SignInStep(engine.Account.SignOut);

    [RelayCommand]
    private void OpenKeysSite() => Links.Site("https://my.telegram.org/apps");

    [RelayCommand]
    private void ShowPrivacy() => ask(new PrivacyModel());

    [RelayCommand]
    private void ChooseNew() => (Error, Step) = ("", SetupStep.NewArchive);

    [RelayCommand]
    private void ChooseOld() => (Error, recovery, KeyFile, Step) = ("", "", "", SetupStep.OldArchive);

    [RelayCommand]
    private void BackToArchive() => (Error, Step) = ("", SetupStep.Archive);

    public async Task CreateArchive(string password, string again)
    {
        if (password.Length < KeyStore.ShortestPassword) Error = $"Нужно не меньше {KeyStore.ShortestPassword} знаков. Лучше всего фраза из нескольких слов.";
        else if (password != again) Error = "Пароли не совпадают. Наберите второй ещё раз.";
        else if (await Try(() => Task.Run(() =>
        {
            engine.Keys.Create(password);
            recovery = engine.Keys.Export(password);
        }))) Step = SetupStep.SaveKey;
    }

    [RelayCommand]
    private async Task SaveKeyFile()
    {
        if (RecoveryModel.ChoosePlace() is not { } path) return;
        if (!await Try(() => File.WriteAllTextAsync(path, recovery))) return;
        engine.Options.Update(options => options with { KeySaved = true });
        NextAfterArchive();
    }

    [RelayCommand]
    private void SaveKeyLater() => NextAfterArchive();

    [RelayCommand]
    private async Task ChooseKeyFile()
    {
        if (RecoveryModel.ChooseFile() is { } path) await TakeKeyFile(path);
    }

    public async Task TakeKeyFile(string path)
    {
        Error = "";
        try
        {
            // Ключ — это одна строка. Если выбрали огромный чужой файл, читать его целиком незачем.
            var text = new FileInfo(path).Length > 4096 ? "" : (await File.ReadAllTextAsync(path)).Trim();
            if (!RecoveryKey.Looks(text)) Error = "Это не ключ восстановления МедиаСейфа.";
            else (recovery, KeyFile) = (text, Path.GetFileName(path));
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            Error = Messages.Of(e);
        }
    }

    /// <summary>Пароль от ключа становится и паролем архива на этом компьютере. Потом его можно сменить.</summary>
    public async Task OpenArchive(string password)
    {
        if (recovery.Length == 0) Error = "Сначала выберите файл с ключом.";
        else if (password.Length == 0) Error = "Введите пароль архива.";
        else
        {
            var fits = false;
            if (!await Try(() => Task.Run(() => fits = engine.Keys.Import(recovery, password, password)))) return;
            if (!fits)
            {
                Error = "Пароль к этому ключу не подошёл.";
                return;
            }
            engine.Options.Update(options => options with { KeySaved = true });
            NextAfterArchive();
        }
    }

    private Task Complain(string text)
    {
        Error = text;
        return Task.CompletedTask;
    }

    private async Task SignInStep(Func<Task> work)
    {
        if (IsBusy) return;
        IsBusy = true;
        Error = "";
        try
        {
            await work();
        }
        catch (TdError e)
        {
            Error = Messages.SignIn(e);
        }
        finally
        {
            IsBusy = false;
        }
    }
}
