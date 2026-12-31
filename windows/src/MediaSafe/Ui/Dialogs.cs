using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MediaSafe.Crypto;
using MediaSafe.Media;
using MediaSafe.Telegram;

namespace MediaSafe.Ui;

/// <summary>Окошко поверх главного. Закрывается кнопкой, клавишей Esc или когда дело сделано.</summary>
public abstract partial class DialogModel : ObservableObject
{
    [ObservableProperty, NotifyPropertyChangedFor(nameof(IsFree))] private bool isBusy;
    [ObservableProperty] private string error = "";

    public bool IsFree => !IsBusy;

    /// <summary>На экране ключ или пароль: снимать его нельзя.</summary>
    public virtual bool HasSecrets => false;

    public event Action? Closed;

    /// <summary>Данные вокруг могли измениться, пока окошко открыто.</summary>
    public virtual void Refresh()
    {
    }

    [RelayCommand]
    public void Close() => Closed?.Invoke();

    /// <summary>Esc сначала возвращает на шаг назад, если есть куда. Правда, если вернулись.</summary>
    public virtual bool StepBack() => false;

    /// <summary>Выполняет дело и показывает отказ словами. Правда, если всё получилось.</summary>
    protected async Task<bool> Try(Func<Task> work)
    {
        if (IsBusy) return false;
        IsBusy = true;
        Error = "";
        try
        {
            await work();
            return true;
        }
        catch (Exception e) when (e is TdError or IOException or UnauthorizedAccessException or SealBrokenException)
        {
            Error = Messages.Of(e);
        }
        catch (InvalidOperationException)
        {
            // Архив заперли, пока окошко было открыто. Оно и так сейчас закроется.
        }
        finally
        {
            IsBusy = false;
        }
        return false;
    }
}

/// <summary>Вопрос с двумя кнопками, а иногда с тремя.</summary>
/// <param name="title">Сам вопрос.</param>
/// <param name="text">Пояснение.</param>
/// <param name="accept">Надпись на главной кнопке.</param>
/// <param name="work">Что она делает.</param>
/// <param name="dangerous">Вернуть сделанное будет нельзя: кнопка красная.</param>
/// <param name="other">Второй ответ. Пусто, если его нет.</param>
/// <param name="otherWork">Что он делает.</param>
public sealed partial class QuestionModel(string title, string text, string accept, Func<Task> work, bool dangerous = false, string other = "", Func<Task>? otherWork = null) : DialogModel
{
    public string Title { get; } = title;
    public string Text { get; } = text;
    public string Accept { get; } = accept;
    public string Other { get; } = other;
    public bool IsDangerous { get; } = dangerous;
    public bool IsCalm => !IsDangerous;

    [RelayCommand]
    private async Task Agree()
    {
        if (await Try(work)) Close();
    }

    [RelayCommand]
    private async Task Decide()
    {
        if (otherWork is not null && await Try(otherWork)) Close();
    }
}

/// <summary>Сообщение, которое надо просто прочитать.</summary>
public sealed class NoteModel(string title, string text) : DialogModel
{
    /// <summary>О программе.</summary>
    public static NoteModel About() => new($"{AppInfo.Name} {AppInfo.Version}",
        "Telegram в Telegram: в настоящей группе лежит только шифр, а здесь вы видите всё как есть.\n\nПрограмма неофициальная и с компанией Telegram не связана. Работает через официальную библиотеку TDLib.");

    public string Title { get; } = title;
    public string Text { get; } = text;
}

/// <summary>Какой пользователь хочет видеть категорию.</summary>
/// <param name="Name">Название.</param>
/// <param name="Icon">Эмодзи. Null — первая буква названия.</param>
/// <param name="Picture">Своя картинка. Пустая — убрать, null — оставить прежнюю.</param>
public sealed record CategoryLook(string Name, string? Icon, byte[]? Picture);

/// <summary>Название и значок категории: новой или прежней.</summary>
public sealed partial class CategoryModel : DialogModel
{
    private const int PictureSide = 256;

    private readonly string before;
    private readonly IReadOnlyCollection<string> taken;
    private readonly Func<CategoryLook, Task> save;
    private string? icon;
    private byte[]? picture;

    [ObservableProperty] private string name;

    /// <param name="title">Заголовок окошка.</param>
    /// <param name="accept">Надпись на кнопке.</param>
    /// <param name="known">Прежняя категория. Null, если она новая.</param>
    /// <param name="emblem">Её нынешний значок.</param>
    /// <param name="taken">Занятые названия.</param>
    /// <param name="save">Сохранить.</param>
    public CategoryModel(string title, string accept, Vault.CategoryCard? known, Emblem? emblem, IReadOnlyCollection<string> taken, Func<CategoryLook, Task> save)
    {
        (Title, Accept, before, this.taken, this.save) = (title, accept, known?.Name ?? "", taken, save);
        (name, icon) = (before, known?.Icon);
        Emblem = new Emblem(emblem?.Fill ?? Glyphs.Circle(0)) { Picture = emblem?.Picture };
        Describe();
    }

    public string Title { get; }
    public string Accept { get; }

    /// <summary>Как значок будет выглядеть.</summary>
    public Emblem Emblem { get; }

    public IReadOnlyList<string> Icons { get; } =
    [
        "🦊", "🐶", "🐱", "🐻", "🐰", "🐦", "🐟", "🐝", "🌲", "🌸", "🍁", "❄", "☀", "🌙", "⭐", "🔥",
        "❤", "🎁", "🎂", "🎉", "🎵", "🎬", "📷", "🎮", "📁", "📄", "📚", "✏", "💼", "🔧", "🏠", "🚗",
        "✈", "⛵", "🏔", "🏖", "⛪", "✝", "🕯", "🌹", "⚽", "🎨", "👶", "👪", "👤", "💰", "🔑", "🔒",
    ];

    partial void OnNameChanged(string value) => Describe();

    private void Describe()
    {
        Emblem.Sign = icon ?? Glyphs.Initial(Name.Trim().Length == 0 ? "?" : Name);
        Emblem.IsOwn = icon is not null || Emblem.Picture is not null;
    }

    [RelayCommand]
    private void PickIcon(string sign)
    {
        (icon, picture, Emblem.Picture) = (sign, [], null);
        Describe();
    }

    /// <summary>Возвращает первую букву названия.</summary>
    [RelayCommand]
    private void ClearIcon()
    {
        (icon, picture, Emblem.Picture) = (null, [], null);
        Describe();
    }

    [RelayCommand]
    private void PickPicture()
    {
        var dialog = new Microsoft.Win32.OpenFileDialog { Title = "Картинка для категории", Filter = "Картинки|*.jpg;*.jpeg;*.png;*.webp;*.heic;*.bmp;*.gif|Все файлы|*.*" };
        if (dialog.ShowDialog() == true) TakePicture(dialog.FileName);
    }

    /// <summary>Берёт середину картинки: на кружке видна только она.</summary>
    public void TakePicture(string path)
    {
        try
        {
            using var file = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read);
            var whole = Photos.Open(file, PictureSide * 3);
            var side = Math.Min(whole.PixelWidth, whole.PixelHeight);
            var square = new CroppedBitmap(whole, new Int32Rect((whole.PixelWidth - side) / 2, (whole.PixelHeight - side) / 2, side, side));
            var scale = Math.Min(1.0, (double)PictureSide / side);
            picture = Photos.ToJpeg(new TransformedBitmap(square, new ScaleTransform(scale, scale)), quality: 86);
            Emblem.Picture = Photos.Thumb(picture, 0);
            Error = "";
            Describe();
        }
        catch (Exception e) when (e is PhotoUnreadableException or IOException or UnauthorizedAccessException)
        {
            Error = "Эту картинку открыть не получилось. Попробуйте другую, лучше JPG или PNG.";
        }
    }

    [RelayCommand]
    private async Task Save()
    {
        var wanted = Name.Trim();
        if (wanted.Length == 0) Error = "Напишите название.";
        else if (wanted != before && taken.Any(known => string.Equals(known, wanted, StringComparison.CurrentCultureIgnoreCase))) Error = $"Категория «{wanted}» уже есть.";
        else if (await Try(() => save(new CategoryLook(wanted, icon, picture)))) Close();
    }
}

/// <summary>Что увидит Telegram, а чего не увидит.</summary>
public sealed class PrivacyModel : DialogModel;
