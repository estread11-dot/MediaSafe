using System.Collections.ObjectModel;
using System.Diagnostics;
using System.Globalization;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MediaSafe.Media;
using MediaSafe.Papers;
using MediaSafe.Storage;
using MediaSafe.Telegram;
using MediaSafe.Vault;
using MediaSafe.Work;

namespace MediaSafe.Ui;

/// <summary>Главный экран: слева группы с категориями, справа материалы.</summary>
public sealed partial class ShellModel : ObservableObject, IViewerHost
{
    /// <summary>Быстрее этого человек перемен не замечает, и беречь силы незачем.</summary>
    private static readonly TimeSpan Quick = TimeSpan.FromMilliseconds(30);

    private static readonly StringComparer ByName = StringComparer.Create(CultureInfo.GetCultureInfo("ru-RU"), CompareOptions.IgnoreCase | CompareOptions.NumericOrdering);

    private readonly Engine engine;
    private readonly Themes themes;
    private readonly Action<DialogModel> ask;
    private readonly Action<string, string?> tell;
    private readonly ThumbLoader loader;
    private readonly Dictionary<(long, string), ItemModel> items = [];
    private readonly Dictionary<(long, string), Emblem> emblems = [];
    private readonly Dictionary<string, HeadingRow> headings = [];
    private readonly HashSet<long> collapsed = [];
    private readonly CancellationTokenSource closing = new();

    private (int Catalog, int Places, string Search, Options Options, PlaceRow? Place, int Columns, DateTime Today, int Reserve) seen;
    private (int Catalog, int Outbox, int Troubles, IReadOnlyList<ItemModel> Shown) states;
    private (int Outbox, int Places) badges = (-1, 0);

    /// <summary>Когда раскладывали материалы в последний раз и сколько это заняло.</summary>
    private (long At, TimeSpan Cost) laid;

    /// <summary>Материалы на экране, которые ещё не отправлены.</summary>
    private readonly List<(ItemModel Item, Shipment Shipment)> leaving = [];
    private IReadOnlyList<ItemModel> shown = [];
    private int columns = 4;
    private double pictureHeight = 130;

    [ObservableProperty] private PlaceRow? place;
    [ObservableProperty, NotifyPropertyChangedFor(nameof(IsSearching), nameof(IsFeed))] private string search = "";
    [ObservableProperty] private string title = "";
    [ObservableProperty] private string about = "";
    [ObservableProperty] private string empty = "";
    [ObservableProperty] private bool canAttach;
    [ObservableProperty, NotifyPropertyChangedFor(nameof(IsPicking), nameof(PickedText))] private int picked;
    [ObservableProperty] private bool isDrawerOpen;
    [ObservableProperty] private PaperView? paper;
    [ObservableProperty] private ViewerModel? viewer;

    /// <summary>Музыка в полоске наверху. Null, если ничего не играет.</summary>
    [ObservableProperty] private MusicModel? music;

    /// <param name="engine">Программа без окна.</param>
    /// <param name="themes">Светлая или тёмная тема.</param>
    /// <param name="ask">Показать окошко.</param>
    /// <param name="tell">Показать короткую надпись. Второе значение — файл, который можно показать в папке.</param>
    public ShellModel(Engine engine, Themes themes, Action<DialogModel> ask, Action<string, string?> tell)
    {
        (this.engine, this.themes, this.ask, this.tell) = (engine, themes, ask, tell);
        loader = new ThumbLoader(engine);
        Status = new StatusModel(engine, Rescue);
        Videos = new FeedVideos(engine);
        Refresh();
    }

    public StatusModel Status { get; }

    /// <summary>Видео, которые играют прямо в ленте.</summary>
    public FeedVideos Videos { get; }

    public ObservableCollection<PlaceRow> Places { get; } = [];

    /// <summary>Лента. Видна, если не выбран другой вид и ничего не ищут.</summary>
    public FeedModel Feed { get; } = new();

    /// <summary>Галерея и список: заголовки, плитки по несколько штук или строки.</summary>
    public ObservableCollection<object> Rows { get; } = [];

    public bool IsSearching => Search.Trim().Length > 0;
    public bool IsPicking => Picked > 0;
    public string PickedText => $"Выбрано: {Picked}";
    public ShelfView View => engine.Options.Current.View;

    /// <summary>Найденное удобнее смотреть списком: в нём видны названия.</summary>
    private ShelfView Shown => IsSearching && View == ShelfView.Feed ? ShelfView.List : View;

    public bool IsFeed => Shown == ShelfView.Feed;
    public SortBy Sort => engine.Options.Current.Sort;
    public bool SortBackwards => engine.Options.Current.SortBackwards;
    public bool NeedsKeySaved => !engine.Options.Current.KeySaved;

    /// <summary>Есть группа без запасной: случайно удалённое в ней не вернуть.</summary>
    [ObservableProperty] private bool needsInsurance;
    public string Account => engine.Account.State.Value is SignIn.Ready { Name.Length: > 0 } ready ? ready.Name : "Telegram";
    public string AccountInitial => Glyphs.Initial(Account);
    public string Version => $"Версия {AppInfo.Version}";
    public bool IsDark
    {
        get => themes.IsDark;
        set
        {
            engine.Options.Update(options => options with { Theme = value ? ThemeChoice.Dark : ThemeChoice.Light });
            OnPropertyChanged();
        }
    }

    partial void OnPlaceChanged(PlaceRow? value)
    {
        Search = "";
        ClearPicked();
        Refresh();
    }

    partial void OnSearchChanged(string value)
    {
        ClearPicked();
        Refresh();
    }

    /// <summary>Ширина места под плитки: от неё зависит, сколько их в ряду.</summary>
    public void Fit(double width)
    {
        const double wanted = 186, gap = 18;
        if (width <= 0) return;
        var fits = Math.Max(2, (int)Math.Round(width / wanted));
        var height = Math.Round((width / fits - gap) * 0.75);
        var isOther = fits != columns || Math.Abs(height - pictureHeight) >= 1;
        if (!Feed.Fit(width) && !isOther) return;
        (columns, pictureHeight) = (fits, height);
        seen = default;
        Refresh();
    }

    /// <param name="calm">Напомнили часы, а не человек. Тогда большой архив можно перекладывать и пореже.</param>
    public void Refresh(bool calm = false)
    {
        Status.Refresh(engine.Account.ServerNow);
        Paper = engine.Papers.Current(IsDark);
        var now = (Catalog: engine.Catalog.Version, Places: engine.PlacesVersion, Search, Options: engine.Options.Current, Place, columns, DateTime.Today, engine.Reserve.Version);
        // Во время загрузки каталог меняется по много раз в секунду, и в большом архиве окно только и делало бы,
        // что перекладывало плитки.
        if (now != seen && (!calm || laid.Cost < Quick || Stopwatch.GetElapsedTime(laid.At) > laid.Cost * 8))
        {
            var start = Stopwatch.GetTimestamp();
            if (now.Options != seen.Options)
                foreach (var name in new[] { nameof(View), nameof(IsFeed), nameof(Sort), nameof(SortBackwards), nameof(NeedsKeySaved), nameof(IsDark) }) OnPropertyChanged(name);
            seen = now;
            RefreshPlaces();
            RefreshItems();
            seen = seen with { Place = Place };
            Viewer?.Refresh(item => engine.Catalog.Find(item.ChatId)?.Items.ContainsKey(item.Id) == true);
            laid = (Stopwatch.GetTimestamp(), Stopwatch.GetElapsedTime(start));
        }
        RefreshBadges();
        RefreshStates();
        if (Videos.CanResume()) OnPropertyChanged(nameof(Videos));
        OnPropertyChanged(nameof(Account));
        OnPropertyChanged(nameof(AccountInitial));
    }

    private void RefreshPlaces()
    {
        var known = Places.ToList();
        var wanted = new List<PlaceRow>();
        foreach (var archive in engine.Catalog.All)
        {
            var row = known.OfType<ArchiveRow>().FirstOrDefault(row => row.ChatId == archive.ChatId) ?? new ArchiveRow(archive.ChatId);
            wanted.Add(row);
            var counts = archive.Items.Values.CountBy(held => archive.CategoryOf(held.Card)).ToDictionary();
            var lost = engine.TryPlace(archive.ChatId, out var info) && info is null;
            row.Title = archive.Title;
            row.Emblem = EmblemOf(archive);
            row.IsTrouble = lost || info is { CanSend: false } or { IsOpen: true } or { AutoDelete: > 0 };
            row.About = lost ? "группа недоступна" : info is { AutoDelete: > 0 } ? "включено автоудаление!" : info is { IsOpen: true } ? "группа стала открытой!" : info is { CanSend: false } ? "отправлять нельзя" : archive.Items.IsEmpty ? archive.IsComplete ? "пусто" : "читаю каталог…" : Words.Items(archive.Items.Count);
            row.IsInsured = archive.ReserveId != 0;
            row.Insurance = InsuranceModel.Describe(row.IsInsured, engine.Reserve.ViewOf(archive.ChatId));
            row.IsExpanded = !collapsed.Contains(archive.ChatId);
            if (!row.IsExpanded) continue;
            foreach (var category in archive.LiveCategories) wanted.Add(Fill(category.Id, category.Name));
            if (archive.LiveCategories.Any() && counts.ContainsKey("")) wanted.Add(Fill("", "Без категории"));
            wanted.Add(known.OfType<NewCategoryRow>().FirstOrDefault(row => row.ChatId == archive.ChatId) ?? new NewCategoryRow(archive.ChatId) { Title = "Новая категория" });

            CategoryRow Fill(string id, string name)
            {
                var place = known.OfType<CategoryRow>().FirstOrDefault(row => row.ChatId == archive.ChatId && row.Id == id) ?? new CategoryRow(archive.ChatId, id);
                (place.Title, place.Count) = (name, counts.GetValueOrDefault(id) is > 0 and var count ? count.ToString("N0") : "");
                place.Emblem = EmblemOf(archive, id);
                return place;
            }
        }
        Places.Become(wanted);
        NeedsInsurance = !engine.Options.Current.NoInsurance && engine.Catalog.All.Any(archive => archive.IsComplete && (archive.ReserveId == 0 || engine.Reserve.ViewOf(archive.ChatId).IsLost) && !(engine.TryPlace(archive.ChatId, out var info) && info is null));
        if (Place is null || !Places.Contains(Place)) Place = Places.FirstOrDefault(row => Place is not null && row.ChatId == Place.ChatId) ?? Places.FirstOrDefault();
    }

    /// <summary>Логотип группы: тот же, что стоит у неё в Telegram.</summary>
    private Emblem EmblemOf(Archive archive)
    {
        if (!emblems.TryGetValue((archive.ChatId, ""), out var emblem)) emblems.Add((archive.ChatId, ""), emblem = new Emblem(Glyphs.Circle(archive.ChatId)));
        (emblem.Name, emblem.Sign) = (archive.Title, Glyphs.Initial(archive.Title));
        if (emblem.Source == archive.FaceKey) return emblem;
        emblem.Source = archive.FaceKey;
        emblem.Picture = Glyphs.FromBase64(archive.Face);
        return emblem;
    }

    /// <summary>Логотип категории: своя картинка, эмодзи или первая буква. Без категории виден логотип группы.</summary>
    private Emblem EmblemOf(Archive archive, string category)
    {
        if (!archive.Categories.TryGetValue(category, out var held) || held.Card.Gone) return EmblemOf(archive);
        if (!emblems.TryGetValue((archive.ChatId, category), out var emblem)) emblems.Add((archive.ChatId, category), emblem = new Emblem(Glyphs.Circle(category)) { IsCategory = true });
        var card = held.Card;
        (emblem.Name, emblem.Sign, emblem.IsOwn) = (card.Name, card.Icon ?? Glyphs.Initial(card.Name), card.Icon is not null || card.Thumb > 0);
        if (emblem.Source == held.File) return emblem;
        emblem.Source = held.File;
        if (card.Thumb == 0) emblem.Picture = null;
        else LoadPicture(emblem, archive.ChatId, held.File).Watch("Картинка категории");
        return emblem;
    }

    private async Task LoadPicture(Emblem emblem, long chatId, string file)
    {
        try
        {
            var picture = await Task.Run(async () => Photos.Thumb(await engine.Synchronizer.ThumbOf(chatId, file, closing.Token), 0));
            if (!closing.IsCancellationRequested && emblem.Source == file) emblem.Picture = picture;
        }
        catch (TdError)
        {
            // Нет связи. Спросим снова, когда что-нибудь изменится, а пока видна буква.
            if (emblem.Source == file) emblem.Source = "";
        }
    }

    /// <summary>Сколько ещё не отправлено в каждую группу.</summary>
    private void RefreshBadges()
    {
        var now = (engine.Outbox.Version, Places.Count);
        if (now == badges) return;
        badges = now;
        foreach (var row in Places.OfType<ArchiveRow>()) row.Badge = engine.Outbox.Items.Count(shipment => shipment.ChatId == row.ChatId) is > 0 and var waiting ? waiting.ToString() : "";
    }

    private void RefreshItems()
    {
        var today = DateTime.Today;
        var words = Words.Plain(Search).Split(' ', StringSplitOptions.RemoveEmptyEntries);
        // «2 января 2027» ищется как день, а не как три слова: двойка есть и в самом 2027.
        var day = Words.ParseDay(Search, today, out var anyYear);
        var found = new List<ItemModel>();
        var alive = new HashSet<(long, string)>();
        foreach (var archive in engine.Catalog.All)
        {
            var here = words.Length > 0 || Place?.ChatId == archive.ChatId;
            foreach (var held in archive.Items.Values)
            {
                alive.Add((archive.ChatId, held.Card.Id));
                if (!here) continue;
                var category = archive.CategoryOf(held.Card);
                if (words.Length == 0 && Place is CategoryRow row && row.Id != category) continue;
                var item = ModelOf(archive, held);
                if (words.Length == 0 || (day is { } wanted ? item.IsFrom(wanted, anyYear) || item.Says(string.Join(' ', words)) : item.Has(words, today))) found.Add(item);
            }
        }
        foreach (var gone in items.Keys.Where(key => !alive.Contains(key)).ToList()) items.Remove(gone);
        if (IsFeed)
        {
            shown = [.. found.OrderBy(item => item.Added).ThenBy(item => item.Id, StringComparer.Ordinal)];
            Feed.Show(shown, item => EmblemOf(engine.Catalog.Find(item.ChatId)!, item.Card.Category), named: Place is ArchiveRow, today);
            Rows.Clear();
        }
        else
        {
            shown = Sorted(found);
            Lay(today);
            Feed.Clear();
        }
        Picked = shown.Count(item => item.IsPicked);

        var current = Place is null ? null : engine.Catalog.Find(Place.ChatId);
        Title = words.Length > 0 ? "Поиск" : Place?.Title ?? "";
        About = words.Length > 0 ? $"Найдено: {shown.Count}" : shown.Count == 0 ? current?.Title ?? "" : $"{Words.Items(shown.Count)}, {Words.Size(shown.Sum(item => item.Card.Size))}";
        Empty = shown.Count > 0 ? "" : words.Length > 0 ? "Ничего не нашлось" : current is null ? "" : !current.IsComplete ? "Читаю каталог…" : "Здесь пока пусто.\nПеретащите сюда фото, видео или любые другие файлы" + (engine.Options.Current.Folders is null ? "." : ",\nили положите их в папку на компьютере.");
        CanAttach = words.Length == 0 && Place is not null;
    }

    private ItemModel ModelOf(Archive archive, Held<ItemCard> held)
    {
        if (!items.TryGetValue((archive.ChatId, held.Card.Id), out var item)) items.Add((archive.ChatId, held.Card.Id), item = new ItemModel(loader, archive.ChatId, held.Card.Id));
        item.Show(held, archive.CategoryOf(held.Card) is { Length: > 0 } category ? archive.Categories[category].Card.Name : "");
        item.IsVeiled = engine.Options.Current.HideVideos && held.Card.Type == ItemType.Video;
        return item;
    }

    private List<ItemModel> Sorted(List<ItemModel> found)
    {
        IOrderedEnumerable<ItemModel> order = Sort switch
        {
            SortBy.Name => found.OrderBy(item => item.Name, ByName),
            SortBy.Type => found.OrderBy(item => item.Card.Type).ThenByDescending(item => item.Card.Created),
            SortBy.Size => found.OrderByDescending(item => item.Card.Size),
            _ => found.OrderByDescending(item => item.Card.Created),
        };
        var list = order.ThenBy(item => item.Id, StringComparer.Ordinal).ToList();
        if (SortBackwards) list.Reverse();
        return list;
    }

    /// <summary>Раскладывает материалы по рядам. Ряды, которые уже есть на экране, меняют содержимое, а не заменяются: так прокрутка остаётся на месте.</summary>
    private void Lay(DateTime today)
    {
        var wanted = new List<object>();
        var tiles = Rows.OfType<TileRow>().ToList();
        var used = 0;
        string? group = null;
        var row = new List<ItemModel>();
        foreach (var item in shown)
        {
            var text = Sort switch
            {
                SortBy.Date => Words.Month(item.Card.Created.ToLocalTime().DateTime, today),
                SortBy.Type => item.Kind,
                _ => "",
            };
            if (text != group || row.Count == columns) Flush();
            if (text != group && text.Length > 0) wanted.Add(headings.TryGetValue(text, out var heading) ? heading : headings[text] = new HeadingRow { Text = text });
            group = text;
            if (Shown == ShelfView.List) wanted.Add(item);
            else row.Add(item);
        }
        Flush();
        Rows.Become(wanted);

        void Flush()
        {
            if (row.Count == 0) return;
            var line = used < tiles.Count ? tiles[used] : new TileRow();
            used++;
            if (!line.Items.SequenceEqual(row)) line.Items = [.. row];
            (line.Columns, line.PictureHeight) = (columns, pictureHeight);
            wanted.Add(line);
            row.Clear();
        }
    }

    private void RefreshStates()
    {
        // Между переменами меняется только то, что ещё отправляется. Остальные тысячи материалов не трогаем.
        var now = (engine.Catalog.Version, engine.Outbox.Version, engine.Uploader.TroubleVersion, shown);
        var isChanged = false;
        if (now != states)
        {
            states = now;
            leaving.Clear();
            var waiting = new Dictionary<string, Shipment>();
            foreach (var shipment in engine.Outbox.Items)
                foreach (var file in shipment.Files)
                    if (DocName.Parse(file.Name) is { } name) waiting[name.Id] = shipment;
            foreach (var item in shown)
                // Пока ждёт отправки только правка названия, сам материал уже на месте.
                if (waiting.TryGetValue(item.Id, out var shipment)) leaving.Add((item, shipment));
                else item.State = engine.Catalog.Find(item.ChatId)?.HasOriginal(item.Card) == true ? ItemState.Stored : ItemState.Missing;
            isChanged = true;
        }
        var view = engine.Uploader.View;
        foreach (var (item, shipment) in leaving)
        {
            var isNow = view.Phase == UploadPhase.Working && view.Current == shipment.Id;
            item.Fraction = isNow ? (double)view.Done / Math.Max(1, shipment.Size) : (double)shipment.Sent / Math.Max(1, shipment.Size);
            var state = isNow ? ItemState.Sending : engine.Uploader.TroubleOf(shipment.Id) is not null ? ItemState.Refused : ItemState.Waiting;
            isChanged |= state != item.State;
            item.State = state;
        }
        if (isChanged) Feed.Sum();
    }

    /// <summary>Архив запирается: на экране и в памяти ничего расшифрованного остаться не должно.</summary>
    public void Dispose()
    {
        closing.Cancel();
        CloseViewer();
        Videos.Pause(true);
        StopMusic();
        loader.Close();
        PaperPainter.Forget();
        Feed.Clear();
        foreach (var emblem in emblems.Values) emblem.Picture = null;
        emblems.Clear();
        Rows.Clear();
        Places.Clear();
        items.Clear();
        leaving.Clear();
        shown = [];
        states = default;
    }

    // Слева

    [RelayCommand]
    private void ToggleExpanded(ArchiveRow row)
    {
        if (!collapsed.Remove(row.ChatId)) collapsed.Add(row.ChatId);
        seen = default;
        Refresh();
    }

    [RelayCommand]
    private void AddGroup()
    {
        IsDrawerOpen = false;
        var picker = new PickerModel(engine);
        picker.Added += chat =>
        {
            Refresh();
            Place = Places.OfType<ArchiveRow>().FirstOrDefault(row => row.ChatId == chat.Id) ?? Place;
        };
        ask(picker);
        picker.Load().Watch("Список групп");
    }

    [RelayCommand]
    private void AddCategory(PlaceRow? row)
    {
        IsDrawerOpen = false;
        if ((row ?? Place)?.ChatId is not { } chatId || engine.Catalog.Find(chatId) is not { } archive) return;
        ask(new CategoryModel("Новая категория", "Создать", null, null, [.. archive.LiveCategories.Select(known => known.Name)], look =>
        {
            var id = engine.AddCategory(chatId, look.Name, look.Icon, look.Picture);
            collapsed.Remove(chatId);
            Refresh();
            Place = Places.OfType<CategoryRow>().FirstOrDefault(known => known.ChatId == chatId && known.Id == id) ?? Place;
            return Task.CompletedTask;
        }));
    }

    /// <summary>Название и значок категории.</summary>
    [RelayCommand]
    private void ChangeCategory(CategoryRow row)
    {
        if (engine.Catalog.Find(row.ChatId) is not { } archive || !archive.Categories.TryGetValue(row.Id, out var held)) return;
        ask(new CategoryModel("Категория", "Сохранить", held.Card, row.Emblem, [.. archive.LiveCategories.Select(known => known.Name)],
            look => engine.ChangeCategory(row.ChatId, row.Id, card => card with { Name = look.Name, Icon = look.Icon }, look.Picture)));
    }

    [RelayCommand]
    private void RemoveCategory(CategoryRow row) => ask(new QuestionModel($"Убрать категорию «{row.Title}»?",
        "Сами материалы останутся в архиве, просто без категории.", "Убрать", () => engine.ChangeCategory(row.ChatId, row.Id, card => card with { Gone = true })));

    [RelayCommand]
    private void RemoveGroup(ArchiveRow row) => ask(new QuestionModel($"Убрать «{row.Title}» из программы?",
        "В Telegram ничего не удалится. Когда добавите эту группу снова, каталог восстановится сам.", "Убрать", () =>
        {
            if (engine.Outbox.Items.Any(shipment => shipment.ChatId == row.ChatId)) throw new TdError(400, "В эту группу ещё не всё отправлено. Дождитесь конца отправки");
            engine.Catalog.Remove(row.ChatId);
            return Task.CompletedTask;
        }));

    // Наверху справа

    /// <summary>Лента, галерея или список.</summary>
    [RelayCommand]
    private void ShowAs(ShelfView view)
    {
        engine.Options.Update(options => options with { View = view });
        Refresh();
    }

    /// <summary>Одной кнопкой из ленты в галерею и обратно.</summary>
    [RelayCommand]
    private void ToggleGallery() => ShowAs(View == ShelfView.Feed ? ShelfView.Tiles : ShelfView.Feed);

    /// <summary>Открывает календарь. Нажатие на дату в ленте открывает его сразу на этом дне.</summary>
    [RelayCommand]
    private void OpenCalendar(DayRow? from)
    {
        if (Place is null || engine.Catalog.Find(Place.ChatId) is not { } archive) return;
        var here = archive.Items.Values.Where(held => Place is not CategoryRow row || row.Id == archive.CategoryOf(held.Card)).Select(held => ModelOf(archive, held)).OrderBy(item => item.Added).ToList();
        if (here.Count == 0)
        {
            ask(new NoteModel("Календарь", "Здесь пока ничего нет. Когда появятся материалы, в календаре будут видны дни, в которые вы их добавили."));
            return;
        }
        var days = here.GroupBy(item => item.Added.Date).ToDictionary(day => day.Key, day => new DayContent(day.Count(), day.Where(item => item.IsVisual).MinBy(item => item.IsVeiled)));
        ask(new CalendarModel(days, from?.Day ?? days.Keys.Max(), DateTime.Today, day =>
        {
            GoToFeed();
            Feed.Reveal(day);
        }));
    }

    /// <summary>Находит материал в ленте: из поиска или галереи видно, что было рядом с ним.</summary>
    [RelayCommand]
    public void ShowInFeed(ItemModel item)
    {
        if (Place?.ChatId != item.ChatId || Place is CategoryRow row && row.Id != item.Card.Category) Place = Places.OfType<ArchiveRow>().FirstOrDefault(known => known.ChatId == item.ChatId) ?? Place;
        GoToFeed();
        Feed.Reveal(item.Id);
    }

    private void GoToFeed()
    {
        Search = "";
        ShowAs(ShelfView.Feed);
    }

    /// <summary>Повторный выбор того же порядка разворачивает его.</summary>
    [RelayCommand]
    private void SortAs(SortBy sort) => engine.Options.Update(options => options with { Sort = sort, SortBackwards = options.Sort == sort && !options.SortBackwards });

    // Материалы

    [RelayCommand]
    private void Attach()
    {
        var kinds = string.Join(';', new[] { ItemType.Photo, ItemType.Video, ItemType.Audio }.SelectMany(Kinds.Extensions).Select(extension => "*" + extension));
        var dialog = new Microsoft.Win32.OpenFileDialog { Title = "Что добавить в архив", Multiselect = true, Filter = $"Все файлы|*.*|Фото, видео и звук|{kinds}" };
        if (dialog.ShowDialog() == true) Accept(dialog.FileNames);
    }

    /// <summary>Файлы и папки, которые выбрали или перетащили в окно.</summary>
    public void Accept(IReadOnlyList<string> paths, PlaceRow? to = null)
    {
        if ((to ?? Place) is not { } target) return;
        var files = new List<ImportRow>();
        foreach (var path in paths)
        {
            try
            {
                if (Directory.Exists(path)) files.AddRange(new DirectoryInfo(path).EnumerateFiles("*", new EnumerationOptions { RecurseSubdirectories = true }).Select(file => new ImportRow(file.FullName, file.Length)));
                else if (File.Exists(path)) files.Add(new ImportRow(path, new FileInfo(path).Length));
            }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException)
            {
                ErrorLog.Write("Выбранные файлы", e);
            }
        }
        if (files.Count > 0) ask(new ImportModel(engine, files, target.ChatId, (target as CategoryRow)?.Id ?? ""));
    }

    [RelayCommand]
    private void OpenItem(ItemModel item)
    {
        if (IsPicking) TogglePicked(item);
        else if (!item.IsMedia) Edit(item);
        else if (item.Card.Type == ItemType.Audio) Listen(item);
        else
        {
            var place = Videos.PlaceOf(item);
            Videos.Pause(true);
            if (item.Card.Type == ItemType.Video) Music?.Hold(true);
            Viewer = new ViewerModel(engine, this, [.. shown.Where(known => known.Card.Type is ItemType.Photo or ItemType.Video)], item, place);
        }
    }

    public void CloseViewer()
    {
        if (Viewer is null) return;
        Viewer.Dispose();
        Viewer = null;
        Videos.Pause(false);
        Music?.Hold(false);
        // Лента посмотрит, какие видео снова на виду.
        OnPropertyChanged(nameof(Videos));
    }

    public void LeaveVideo(ItemModel item, TimeSpan place) => Videos.Remember(item, place);

    /// <summary>Окно свернули или снова открыли: пока его не видно, видео в ленте стоят.</summary>
    public void Watch(bool isWatched)
    {
        Videos.Pause(!isWatched || Viewer is not null);
        OnPropertyChanged(nameof(Videos));
    }

    /// <summary>Нажатие на песню включает её, а на ту, что уже играет, ставит на паузу.</summary>
    private void Listen(ItemModel item)
    {
        if (Music?.Item == item)
        {
            Music.Toggle();
            return;
        }
        StopMusic();
        if (item.State == ItemState.Missing)
        {
            ask(new NoteModel("Этой записи пока нет", "Файла ещё нет в Telegram. Возможно, другое устройство не закончило отправку."));
            return;
        }
        var music = new MusicModel(engine, [.. shown.Where(known => known.Card.Type == ItemType.Audio && known.State != ItemState.Missing)], item);
        music.Closed += () => Music = null;
        Music = music;
    }

    private void StopMusic()
    {
        Music?.Dispose();
        Music = null;
    }

    [RelayCommand]
    public void TogglePicked(ItemModel item)
    {
        item.IsPicked = !item.IsPicked;
        Picked = shown.Count(known => known.IsPicked);
    }

    [RelayCommand]
    public void ClearPicked()
    {
        foreach (var item in shown) item.IsPicked = false;
        Picked = 0;
    }

    [RelayCommand]
    private void PickAll()
    {
        foreach (var item in shown) item.IsPicked = true;
        Picked = shown.Count;
    }

    private IReadOnlyList<ItemModel> PickedItems => [.. shown.Where(item => item.IsPicked)];

    [RelayCommand]
    private void MovePicked() => Move(PickedItems);

    [RelayCommand]
    private void SavePicked() => Save(PickedItems);

    [RelayCommand]
    private void DeletePicked() => Delete(PickedItems);

    [RelayCommand]
    public void Edit(ItemModel item) => ask(new EditModel(engine, item, Save));

    [RelayCommand]
    private void MoveOne(ItemModel item) => Move([item]);

    [RelayCommand]
    private void SaveOne(ItemModel item) => Save([item]);

    [RelayCommand]
    private void DeleteOne(ItemModel item) => Delete([item]);

    private void Move(IReadOnlyList<ItemModel> chosen)
    {
        if (chosen.Count == 0) return;
        if (chosen.Select(item => item.ChatId).Distinct().Count() > 1) ask(new NoteModel("Материалы из разных групп", "Перемещать можно только материалы одной группы: у каждой свои категории."));
        else ask(new MoveModel(engine, chosen, ClearPicked));
    }

    public void Save(IReadOnlyList<ItemModel> chosen)
    {
        if (chosen.Count == 0) return;
        IReadOnlyList<(ItemModel, string)> files;
        if (chosen.Count == 1)
        {
            var extension = Path.GetExtension(chosen[0].Name);
            var dialog = new Microsoft.Win32.SaveFileDialog
            {
                Title = "Куда сохранить обычную, незашифрованную копию", FileName = CleanName(chosen[0].Name), AddExtension = false,
                Filter = extension.Length > 1 ? $"{chosen[0].Kind} (*{extension})|*{extension}|Все файлы|*.*" : "Все файлы|*.*",
            };
            if (dialog.ShowDialog() != true) return;
            files = [(chosen[0], dialog.FileName)];
        }
        else
        {
            var dialog = new Microsoft.Win32.OpenFolderDialog { Title = "Папка для обычных, незашифрованных копий" };
            if (dialog.ShowDialog() != true) return;
            files = Spread(chosen, dialog.FolderName);
        }
        ask(new SavingModel(engine, files, first =>
        {
            ClearPicked();
            tell(chosen.Count == 1 ? "Обычная копия сохранена. Она уже не зашифрована." : $"Сохранено: {Words.Files(chosen.Count)}. Они уже не зашифрованы.", first);
        }));
    }

    /// <summary>Имена не должны совпасть ни между собой, ни с тем, что в папке уже лежит.</summary>
    internal static IReadOnlyList<(ItemModel, string)> Spread(IReadOnlyList<ItemModel> chosen, string folder)
    {
        var taken = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        return [.. chosen.Select(item =>
        {
            var name = CleanName(item.Name);
            var path = Path.Combine(folder, name);
            for (var copy = 2; File.Exists(path) || !taken.Add(path); copy++) path = Path.Combine(folder, $"{Path.GetFileNameWithoutExtension(name)} ({copy}){Path.GetExtension(name)}");
            return (item, path);
        })];
    }

    internal static string CleanName(string name)
    {
        var clean = string.Concat(name.Select(letter => Path.GetInvalidFileNameChars().Contains(letter) ? '_' : letter)).TrimEnd('.', ' ');
        return clean.Length == 0 ? "файл" : clean;
    }

    public void Delete(IReadOnlyList<ItemModel> chosen)
    {
        if (chosen.Count == 0) return;
        ask(new QuestionModel(chosen.Count == 1 ? $"Удалить «{chosen[0].Name}» из Telegram?" : $"Удалить {Words.Items(chosen.Count)} из Telegram?",
            "Зашифрованные файлы исчезнут из группы и со всех ваших устройств. Вернуть их будет нельзя." + (chosen.Any(item => engine.Folders.Holds(item.Id)) ? " Исходный файл из папки на компьютере уйдёт в Корзину." : ""), "Удалить", async () =>
            {
                foreach (var item in chosen) await engine.Erase(item.ChatId, item.Card);
                ClearPicked();
            }, dangerous: true));
    }

    // Меню сбоку

    [RelayCommand]
    private void ToggleDrawer() => IsDrawerOpen = !IsDrawerOpen;

    [RelayCommand]
    private void OpenSettings()
    {
        IsDrawerOpen = false;
        ask(new OptionsModel(engine, themes, ask));
    }

    [RelayCommand]
    private void OpenGallery()
    {
        IsDrawerOpen = false;
        ask(new PaperGalleryModel(engine, themes, ask));
    }

    [RelayCommand]
    private void SaveKey()
    {
        IsDrawerOpen = false;
        ask(new RecoveryModel(engine));
    }

    /// <summary>Папки на компьютере.</summary>
    [RelayCommand]
    private void OpenFolders()
    {
        IsDrawerOpen = false;
        ask(new FoldersModel(engine, ask));
    }

    /// <summary>Открывает в Проводнике папку этой группы или категории, а если папок ещё нет, предлагает их завести.</summary>
    [RelayCommand]
    private void OpenFolder(PlaceRow? row)
    {
        var place = row ?? Place;
        if (place is null || engine.Folders.PathOf(place.ChatId, (place as CategoryRow)?.Id ?? "") is not { } path) OpenFolders();
        else Links.Folder(path);
    }

    /// <summary>Страховка от случайного удаления.</summary>
    [RelayCommand]
    private void OpenInsurance()
    {
        IsDrawerOpen = false;
        ask(new InsuranceModel(engine, chatId => EmblemOf(engine.Catalog.Find(chatId)!), ask));
    }

    [RelayCommand]
    private void SkipInsurance() => ask(new QuestionModel("Обойтись без страховки?",
        "Если случайно удалить файлы в самом Telegram, вернуть их будет нельзя. Включить страховку можно и потом: три полоски слева вверху, «Страховка от удаления».", "Обойтись", () =>
        {
            engine.Options.Update(options => options with { NoInsurance = true });
            return Task.CompletedTask;
        }));

    /// <summary>Группу удалили целиком, а запасная цела.</summary>
    private void Rescue(long chatId)
    {
        if (engine.Catalog.Find(chatId) is not { } archive) return;
        var late = engine.NotCopied(chatId);
        ask(new QuestionModel($"Восстановить «{archive.Title}»?",
            (late.Count == 0 ? "Основной станет запасная группа: в ней есть все ваши материалы." : $"Основной станет запасная группа. Не успели скопироваться, и восстановить их не получится: {string.Join(", ", late.Take(3).Select(item => $"«{item.Name}»"))}{(late.Count > 3 ? $" и ещё {late.Count - 3}" : "")}.")
            + " А для неё программа заведёт новую запасную. Ничего скачивать и загружать заново не придётся.", "Восстановить", async () =>
            {
                await engine.Rescue(chatId);
                Refresh();
            }));
    }

    [RelayCommand]
    private void ShowPrivacy()
    {
        IsDrawerOpen = false;
        ask(new PrivacyModel());
    }

    [RelayCommand]
    private void Lock() => engine.Lock();
}
