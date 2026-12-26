using System.Collections.ObjectModel;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MediaSafe.Telegram;

namespace MediaSafe.Ui;

/// <summary>Группа в списке выбора.</summary>
public sealed record ChatRow(ChatInfo Info)
{
    public string Title => Info.Title;
    public string Initial => Glyphs.Initial(Info.Title);
    public BitmapSource? Photo { get; } = Glyphs.FromBase64(Info.Photo);
    public Brush Circle { get; } = Glyphs.Circle(Info.Id);

    public string About => (Info.IsChannel ? Info.Mine ? "ваш канал" : "канал" : Info.Mine ? "ваша группа" : "группа") + ", "
        + (Info.Members <= 1 ? "только вы" : Info.IsChannel ? Words.Count(Info.Members, "подписчик", "подписчика", "подписчиков") : Words.Members(Info.Members))
        + (Info.AutoDelete > 0 ? ", автоудаление " + Words.After(Info.AutoDelete) : "");
}

/// <summary>Создать новую закрытую группу или выбрать из тех, куда пользователю можно отправлять файлы.</summary>
public sealed partial class PickerModel(Engine engine) : DialogModel
{
    private IReadOnlyList<ChatRow> all = [];

    [ObservableProperty] private string newTitle = "";
    [ObservableProperty] private bool asChannel;
    [ObservableProperty] private string search = "";
    [ObservableProperty] private bool isLoading;
    [ObservableProperty] private string empty = "";

    public ObservableCollection<ChatRow> Rows { get; } = [];

    public event Action<ChatInfo>? Added;

    partial void OnSearchChanged(string value) => Filter();

    /// <summary>Список чатов читается только здесь, когда пользователь сам пришёл выбирать.</summary>
    public async Task Load()
    {
        (IsLoading, Empty) = (true, "");
        try
        {
            // Запасные группы выбирать незачем: программа работает с ними сама.
            var connected = engine.Catalog.All.SelectMany(archive => new[] { archive.ChatId, archive.ReserveId }).ToHashSet();
            all = [.. (await engine.Chats.List()).Where(chat => !connected.Contains(chat.Id)).Select(chat => new ChatRow(chat))];
            Filter();
        }
        catch (TdError e)
        {
            Error = Messages.General(e);
        }
        finally
        {
            IsLoading = false;
        }
    }

    private void Filter()
    {
        var wanted = Words.Plain(Search.Trim());
        Rows.Become([.. all.Where(row => Words.Plain(row.Title).Contains(wanted))]);
        Empty = Rows.Count > 0 ? "" : all.Count == 0 ? "Других закрытых групп и каналов, куда вам можно отправлять файлы, нет." : "Такой группы в списке нет.";
    }

    [RelayCommand]
    private async Task Create()
    {
        var title = NewTitle.Trim();
        if (title.Length == 0) Error = "Напишите название.";
        else await Try(async () => Connect(await engine.Chats.Create(title, AsChannel)));
    }

    /// <summary>За то время, пока список был на экране, в группе могли включить автоудаление, поэтому смотрим ещё раз.</summary>
    [RelayCommand]
    private Task Pick(ChatRow row) => Try(async () =>
    {
        var info = await engine.Chats.Find(row.Info.Id) ?? throw new TdError(400, "Chat not found");
        if (info.AutoDelete > 0) throw new TdError(400, Messages.SelfDeleting);
        Connect(info);
    });

    private void Connect(ChatInfo info)
    {
        engine.Connect(info);
        Added?.Invoke(info);
        Close();
    }
}
