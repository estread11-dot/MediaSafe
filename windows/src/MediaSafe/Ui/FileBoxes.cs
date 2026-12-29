using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MediaSafe.Media;
using MediaSafe.Storage;
using MediaSafe.Vault;
using MediaSafe.Work;

namespace MediaSafe.Ui;

/// <summary>Куда положить: группа и категория. Пустой номер категории — без категории.</summary>
public sealed record Shelf(long ChatId, string Category, string Text)
{
    /// <summary>Все полки архивов. Если группа одна, её имя перед каждой категорией повторять незачем.</summary>
    public static IReadOnlyList<Shelf> All(IReadOnlyCollection<Archive> archives) =>
    [
        .. archives.SelectMany(archive => archive.LiveCategories.Select(category => new Shelf(archive.ChatId, category.Id, archives.Count > 1 ? $"{archive.Title}: {category.Name}" : category.Name))
            .Prepend(new Shelf(archive.ChatId, "", archives.Count > 1 ? $"{archive.Title}: без категории" : "Без категории"))),
    ];
}

/// <summary>Файл в окошке отправки.</summary>
public sealed record ImportRow(string Path, long Bytes)
{
    public string Name => System.IO.Path.GetFileName(Path);
    public string Size => Words.Size(Bytes);
    public string Glyph => Glyphs.Of(Kinds.Of(Path).Type);
}

/// <summary>Выбранные файлы: в какую категорию, с каким комментарием и датой.</summary>
public sealed partial class ImportModel : DialogModel
{
    private const int Shown = 4;

    private readonly Engine engine;
    private readonly IReadOnlyList<ImportRow> files;

    [ObservableProperty] private Shelf shelf;
    [ObservableProperty] private string name;
    [ObservableProperty] private string comment = "";
    [ObservableProperty] private string date = "";

    public ImportModel(Engine engine, IReadOnlyList<ImportRow> files, long chatId, string category)
    {
        (this.engine, this.files) = (engine, files);
        Shelves = Shelf.All(engine.Catalog.All);
        shelf = Shelves.FirstOrDefault(known => known.ChatId == chatId && known.Category == category) ?? Shelves[0];
        name = files[0].Name;
        Title = files.Count == 1 ? $"Добавить {Glyphs.Name(Kinds.Of(files[0].Path).Type).ToLower()}" : $"Добавить {Words.Files(files.Count)}";
        Rows = [.. files.Take(Shown)];
        More = files.Count > Shown ? $"и ещё {Words.Files(files.Count - Shown)}, всего {Words.Size(files.Sum(file => file.Bytes))}" : "";
    }

    public string Title { get; }
    public IReadOnlyList<ImportRow> Rows { get; }
    public string More { get; }
    public IReadOnlyList<Shelf> Shelves { get; }
    public bool IsSingle => files.Count == 1;

    [RelayCommand]
    private void Send()
    {
        DateTimeOffset? created = null;
        if (Date.Trim().Length > 0 && (created = Words.ParseDate(Date)) is null)
        {
            Error = "Дату пишите так: 26.12.2026 или 26.12.2026 15:30.";
            return;
        }
        if (IsSingle && Name.Trim().Length == 0)
        {
            Error = "Напишите название.";
            return;
        }
        if (engine.Importer.Add([.. files.Select(file => new ImportJob(Shelf.ChatId, file.Path, new Draft(IsSingle ? Name.Trim() : file.Name, Shelf.Category, Comment.Trim(), created)))])) Close();
    }
}

/// <summary>Сведения о материале. Название, категорию, комментарий и дату можно исправить.</summary>
public sealed partial class EditModel : DialogModel
{
    private readonly Engine engine;
    private readonly ItemModel item;
    private readonly Action<IReadOnlyList<ItemModel>> save;

    [ObservableProperty] private Shelf shelf;
    [ObservableProperty] private string name;
    [ObservableProperty] private string comment;
    [ObservableProperty] private string date;

    public EditModel(Engine engine, ItemModel item, Action<IReadOnlyList<ItemModel>> save)
    {
        (this.engine, this.item, this.save) = (engine, item, save);
        var archive = engine.Catalog.Find(item.ChatId)!;
        Shelves = Shelf.All([archive]);
        shelf = Shelves.First(known => known.Category == archive.CategoryOf(item.Card));
        (name, comment, date) = (item.Card.Name, item.Card.Comment, Words.Typed(item.Card.Created));
        var card = item.Card;
        Facts = string.Join(", ", new[]
        {
            item.Kind.ToLower(), Words.Size(card.Size), card.Width > 0 ? $"{card.Width} на {card.Height}" : "", card.Seconds > 0 ? $"длится {Words.Length(card.Seconds)}" : "",
            card.Parts > 1 ? Words.Count(card.Parts, "часть", "части", "частей") : "",
        }.Where(part => part.Length > 0));
    }

    public ItemModel Item => item;
    public string Title => item.IsNote ? "Сообщение" : "Сведения";
    public string CommentLabel => item.IsNote ? "Текст" : "Комментарий";
    public string CommentHint => item.IsNote ? "Напишите что-нибудь" : "Необязательно";
    public IReadOnlyList<Shelf> Shelves { get; }
    public string Facts { get; }
    public string State => item.Mark;

    [RelayCommand]
    private async Task Save()
    {
        if (Name.Trim().Length == 0)
        {
            Error = "Напишите название.";
            return;
        }
        if (item.IsNote && Comment.Trim().Length == 0)
        {
            Error = "Сообщение не может быть пустым. Если оно не нужно, удалите его.";
            return;
        }
        // Поле показывает минуты, а в карточке есть и секунды: пока дату не трогали, она остаётся прежней.
        var created = Date.Trim() == Words.Typed(item.Card.Created) ? item.Card.Created : Words.ParseDate(Date);
        if (created is null)
        {
            Error = "Дату пишите так: 26.12.2026 или 26.12.2026 15:30.";
            return;
        }
        if (await Try(() => engine.Edit(item.ChatId, item.Id, card => card with { Name = Name.Trim(), Category = Shelf.Category, Comment = Comment.Trim(), Created = created.Value }))) Close();
    }

    [RelayCommand]
    private void SaveCopy()
    {
        Close();
        save([item]);
    }
}

/// <summary>Перенос в другую категорию.</summary>
public sealed partial class MoveModel : DialogModel
{
    private readonly Engine engine;
    private readonly IReadOnlyList<ItemModel> items;
    private readonly Action done;

    [ObservableProperty] private Shelf? shelf;

    public MoveModel(Engine engine, IReadOnlyList<ItemModel> items, Action done)
    {
        (this.engine, this.items, this.done) = (engine, items, done);
        Shelves = Shelf.All([engine.Catalog.Find(items[0].ChatId)!]);
        Title = items.Count == 1 ? items[0].IsNote ? "Переместить сообщение" : $"Переместить «{items[0].Name}»" : $"Переместить {Words.Items(items.Count)}";
    }

    public string Title { get; }
    public IReadOnlyList<Shelf> Shelves { get; }

    [RelayCommand]
    private async Task Move(Shelf to)
    {
        Shelf = to;
        if (!await Try(async () =>
        {
            foreach (var item in items) await engine.Edit(item.ChatId, item.Id, card => card with { Category = to.Category });
        })) return;
        done();
        Close();
    }
}

/// <summary>Расшифровка и запись обычной копии туда, куда указал пользователь.</summary>
public sealed partial class SavingModel : DialogModel
{
    private readonly CancellationTokenSource stopping = new();

    [ObservableProperty] private double percent;
    [ObservableProperty] private string text = "";

    /// <summary>Ложь, если дело встало из-за ошибки и окошко лишь ждёт, когда его закроют.</summary>
    public bool IsWorking => Error.Length == 0;

    public SavingModel(Engine engine, IReadOnlyList<(ItemModel Item, string Path)> files, Action<string> done)
    {
        Closed += stopping.Cancel;
        Run(engine, files, done).Watch("Сохранение копии");
    }

    private async Task Run(Engine engine, IReadOnlyList<(ItemModel Item, string Path)> files, Action<string> done)
    {
        for (var i = 0; i < files.Count && !stopping.IsCancellationRequested; i++)
        {
            var (item, path) = files[i];
            var number = i;
            Text = files.Count == 1 ? item.Name : $"{i + 1} из {files.Count}: {item.Name}";
            try
            {
                var progress = new Progress<double>(share => Percent = 100 * (number + share) / files.Count);
                await engine.Saver.Save(item.ChatId, item.Card, path, ((IProgress<double>)progress).Report, stopping.Token);
            }
            catch (OperationCanceledException)
            {
                return;
            }
            catch (Exception e) when (e is Telegram.TdError or IOException or UnauthorizedAccessException or Crypto.SealBrokenException)
            {
                Error = $"«{item.Name}»: {Messages.Of(e)}";
                return;
            }
        }
        if (stopping.IsCancellationRequested) return;
        done(files[0].Path);
        Close();
    }
}
