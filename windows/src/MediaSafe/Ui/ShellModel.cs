using System.Collections.ObjectModel;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Threading;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MediaSafe.Media;
using MediaSafe.Papers;
using MediaSafe.Storage;
using MediaSafe.Telegram;
using MediaSafe.Vault;
using MediaSafe.Work;

namespace MediaSafe.Ui;

/// <summary>Главный экран, как в Telegram: полоса разделов, список групп и категорий, лента и сведения справа.</summary>
public sealed partial class ShellModel : ObservableObject, IViewerHost
{
    /// <summary>Быстрее этого человек перемен не замечает, и беречь силы незачем.</summary>
    private static readonly TimeSpan Quick = TimeSpan.FromMilliseconds(30);

    private readonly Engine engine;
    private readonly Themes themes;
    private readonly Action<DialogModel> ask;
    private readonly Action<string, string?> tell;
    private readonly ThumbLoader loader;
    private readonly Dictionary<(long, string), ItemModel> items = [];
    private readonly Dictionary<(long, string), Emblem> emblems = [];
    private readonly Dictionary<string, HeadingRow> headings = [];

    /// <summary>Недописанные сообщения: в каждой группе и категории своё.</summary>
    private readonly Dictionary<(long, string), string> drafts = [];
    private readonly CancellationTokenSource closing = new();

    private (int Catalog, int Places, string Search, Options Options, PlaceRow? Place, Section Section, Section Gallery, DateTime Today, int Reserve, int Trusted) seen;
    private (int Catalog, int Outbox, int Troubles, IReadOnlyList<ItemModel> Shown, IReadOnlyList<ItemModel> Gallery) states;
    private (int Outbox, int Catalog, int Places, Section Section) badges = (-1, 0, 0, Section.All);

    private (int Version, IReadOnlyList<ItemModel> Shown, IReadOnlyList<ItemModel> Gallery) trusts;

    /// <summary>Видео, которое сейчас скачивается в открытый файл.</summary>
    private ItemModel? opening;

    /// <summary>О ключе напомним в следующий раз: сейчас попросили не мешать.</summary>
    private bool isKeyLater;

    /// <summary>Когда раскладывали материалы в последний раз и сколько это заняло.</summary>
    private (long At, TimeSpan Cost) laid;

    /// <summary>Материалы на экране, которые ещё не отправлены.</summary>
    private readonly List<(ItemModel Item, Shipment Shipment)> leaving = [];
    private IReadOnlyList<ItemModel> shown = [];

    [ObservableProperty] private PlaceRow? place;

    /// <summary>Раздел на полосе слева: всё подряд или материалы одного вида.</summary>
    [ObservableProperty] private Section section;

    /// <summary>Что набрано в строке внизу.</summary>
    [ObservableProperty, NotifyPropertyChangedFor(nameof(HasTyped))] private string typed = "";

    /// <summary>Вышла новая версия: под списком чатов появляется кнопка, как в Telegram.</summary>
    [ObservableProperty] private bool hasUpdate;

    /// <summary>Важное напоминание: стоит там же, где в Telegram закреплённое сообщение. Null, если напоминать не о чем.</summary>
    [ObservableProperty] private Tip? tip;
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
        saving = new DispatcherTimer(TimeSpan.FromMilliseconds(500), DispatcherPriority.Background, (_, _) => SaveTyped(), Dispatcher.CurrentDispatcher);
        saving.Stop();
        foreach (var (place, text) in engine.Typed.Load())
            if (place.Split('/') is [var chat, var category] && long.TryParse(chat, out var chatId)) drafts[(chatId, category)] = text;
        Refresh();
    }

    /// <summary>Набранное сохраняется, как только перестали печатать: архив может запереться сам.</summary>
    private readonly DispatcherTimer saving;

    partial void OnTypedChanged(string value)
    {
        saving.Stop();
        saving.Start();
    }

    private void SaveTyped()
    {
        saving.Stop();
        if (Place is { } place) drafts[KeyOf(place)] = Typed;
        engine.Typed.Save(drafts.Where(draft => draft.Value.Trim().Length > 0).ToDictionary(draft => $"{draft.Key.Item1}/{draft.Key.Item2}", draft => draft.Value));
    }

    public StatusModel Status { get; }

    /// <summary>Видео, которые играют прямо в ленте.</summary>
    public FeedVideos Videos { get; }

    /// <summary>Группы и категории одним списком, как чаты в Telegram.</summary>
    public ObservableCollection<PlaceRow> Places { get; } = [];

    /// <summary>Разделы на полосе слева. Ненужные можно убрать в настройках.</summary>
    public ObservableCollection<SectionTab> Sections { get; } = [];

    /// <summary>Сведения о выбранной группе или категории.</summary>
    public InfoModel Info { get; } = new();

    /// <summary>Галерея на месте сведений.</summary>
    public GalleryModel Gallery { get; } = new();

    /// <summary>Лента. Видна, пока ничего не ищут.</summary>
    public FeedModel Feed { get; } = new();

    /// <summary>Найденное: строки, а над ними месяцы. Список удобнее ленты, в нём видны названия.</summary>
    public ObservableCollection<object> Rows { get; } = new LongList<object>();

    public bool IsSearching => Search.Trim().Length > 0;
    public bool IsPicking => Picked > 0;
    public string PickedText => $"Выбрано: {Picked}";
    public bool IsFeed => !IsSearching;
    public bool HasTyped => Typed.Trim().Length > 0;

    /// <summary>Снимки, добавленные вместе, собраны в альбомы. Иначе каждый идёт отдельным сообщением, как в каналах Telegram.</summary>
    public bool GroupsPictures
    {
        get => engine.Options.Current.GroupPictures;
        set
        {
            engine.Options.Update(options => options with { GroupPictures = value });
            Refresh();
        }
    }

    /// <summary>Открыта панель со сведениями справа.</summary>
    public bool ShowsInfo
    {
        get => engine.Options.Current.ShowInfo;
        set
        {
            if (!value) CloseGallery();
            engine.Options.Update(options => options with { ShowInfo = value });
            Refresh();
        }
    }

    /// <summary>Порядок в галерее.</summary>
    public SortBy Sort => engine.Options.Current.Sort is SortBy.Type ? SortBy.Date : engine.Options.Current.Sort;

    /// <summary>Фото и видео в галерее идут строками.</summary>
    public bool GalleryAsList
    {
        get => engine.Options.Current.GalleryAsList;
        set
        {
            engine.Options.Update(options => options with { GalleryAsList = value });
            Refresh();
        }
    }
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

    partial void OnPlaceChanged(PlaceRow? oldValue, PlaceRow? newValue)
    {
        // Недописанное остаётся там, где его начали, как черновик в Telegram.
        if (oldValue is not null) drafts[KeyOf(oldValue)] = Typed;
        Typed = newValue is not null && drafts.TryGetValue(KeyOf(newValue), out var draft) ? draft : "";
        Search = "";
        ClearPicked();
        Refresh();
    }

    partial void OnSectionChanged(Section value)
    {
        Search = "";
        ClearPicked();
        Refresh();
    }

    private static (long, string) KeyOf(PlaceRow row) => (row.ChatId, (row as CategoryRow)?.Id ?? "*");

    partial void OnSearchChanged(string value)
    {
        ClearPicked();
        Refresh();
    }

    /// <summary>Ширина ленты: от неё зависит размер картинок.</summary>
    public void Fit(double width)
    {
        if (width > 0 && Feed.Fit(width)) LayAgain();
    }

    /// <summary>Ширина панели справа: от неё зависит, сколько плиток в ряду.</summary>
    public void FitGallery(double width)
    {
        if (width > 0 && Gallery.Fit(width)) LayAgain();
    }

    /// <summary>Раскладывает всё заново, хотя сами материалы и настройки прежние.</summary>
    private void LayAgain()
    {
        seen.Catalog = -1;
        Refresh();
    }

    /// <param name="calm">Напомнили часы, а не человек. Тогда большой архив можно перекладывать и пореже.</param>
    public void Refresh(bool calm = false)
    {
        Status.Refresh(engine.Account.ServerNow);
        Paper = engine.Papers.Current(IsDark);
        var now = (Catalog: engine.Catalog.Version, Places: engine.PlacesVersion, Search, Options: engine.Options.Current, Place, Section, Gallery.Kind, DateTime.Today, engine.Reserve.Version, engine.Trusted.Version);
        // Во время загрузки каталог меняется по много раз в секунду, и в большом архиве окно только и делало бы,
        // что перекладывало плитки.
        if (now != seen && (!calm || laid.Cost < Quick || Stopwatch.GetElapsedTime(laid.At) > laid.Cost * 8))
        {
            var start = Stopwatch.GetTimestamp();
            if (now.Options != seen.Options) Announce(seen.Options, now.Options);
            seen = now;
            RefreshPlaces();
            RefreshItems();
            // Прежнее место и галерея в нём могли пропасть вместе с последним материалом.
            (seen.Place, seen.Gallery) = (Place, Gallery.Kind);
            Viewer?.Refresh(item => engine.Catalog.Find(item.ChatId)?.Items.ContainsKey(item.Id) == true);
            laid = (Stopwatch.GetTimestamp(), Stopwatch.GetElapsedTime(start));
        }
        RefreshBadges();
        RefreshStates();
        RefreshTrust();
        RefreshTip();
        HasUpdate = engine.Updates.Found is not null;
        if (Videos.CanResume()) OnPropertyChanged(nameof(Videos));
        OnPropertyChanged(nameof(Account));
        OnPropertyChanged(nameof(AccountInitial));
    }

    /// <summary>
    /// Говорит окну только о том, что и правда поменялось. На другую группировку лента отвечает прыжком в самый низ, и
    /// открытая панель справа не должна сбивать место, на котором человек остановился.
    /// </summary>
    private void Announce(Options? before, Options after)
    {
        if (before?.Sort != after.Sort || before.SortBackwards != after.SortBackwards) OnPropertyChanged(nameof(Sort));
        if (before?.GalleryAsList != after.GalleryAsList) OnPropertyChanged(nameof(GalleryAsList));
        if (before?.GroupPictures != after.GroupPictures) OnPropertyChanged(nameof(GroupsPictures));
        if (before?.ShowInfo != after.ShowInfo) OnPropertyChanged(nameof(ShowsInfo));
        OnPropertyChanged(nameof(NeedsKeySaved));
        OnPropertyChanged(nameof(IsDark));
    }

    /// <summary>Сколько материалов в одном месте и какой из них последний.</summary>
    private sealed class Tally
    {
        public int Count { get; private set; }
        public Held<ItemCard>? Last { get; private set; }

        public void Take(Held<ItemCard> held)
        {
            Count++;
            if (Last is null || held.Card.AddedAt > Last.Card.AddedAt) Last = held;
        }
    }

    private void RefreshPlaces()
    {
        var known = Places.ToList();
        var wanted = new List<PlaceRow>();
        var totals = new int[Enum.GetValues<Section>().Length];
        foreach (var archive in engine.Catalog.All)
        {
            var row = known.OfType<ArchiveRow>().FirstOrDefault(row => row.ChatId == archive.ChatId) ?? new ArchiveRow(archive.ChatId);
            wanted.Add(row);
            var whole = new Tally();
            var parts = new Dictionary<string, Tally>();
            // Сколько видео в каждой категории и сколько из них лежит открытыми. Раздел на полосе слева здесь ни при чём.
            var videos = new Dictionary<string, (int All, int Opened)>();
            foreach (var held in archive.Items.Values)
            {
                var kind = ItemModel.SectionOf(held.Card);
                totals[(int)Section.All]++;
                totals[(int)kind]++;
                var category = archive.CategoryOf(held.Card);
                if (kind == Section.Videos)
                {
                    var (all, opened) = videos.GetValueOrDefault(category);
                    videos[category] = (all + 1, opened + (engine.Trusted.Find(held.Card.Id) is null ? 0 : 1));
                }
                if (Section != Section.All && Section != kind) continue;
                whole.Take(held);
                if (!parts.TryGetValue(category, out var part)) parts.Add(category, part = new Tally());
                part.Take(held);
            }
            Fill(row, archive, archive.Title, EmblemOf(archive), whole);
            if (whole.Last is { } last && archive.CategoryOf(last.Card) is { Length: > 0 } where) row.Author = archive.Categories[where].Card.Name;
            var lost = engine.TryPlace(archive.ChatId, out var info) && info is null;
            var trouble = lost ? "Группа недоступна" : info is { AutoDelete: > 0 } ? "Включено автоудаление!" : info is { IsOpen: true } ? "Группа стала открытой!" : info is { CanSend: false } ? "Отправлять нельзя" : "";
            row.IsTrouble = trouble.Length > 0;
            if (row.IsTrouble) (row.Author, row.Preview, row.Picture) = ("", trouble, null);
            row.IsInsured = archive.ReserveId != 0;
            row.Insurance = InsuranceModel.Describe(row.IsInsured, engine.Reserve.ViewOf(archive.ChatId));
            row.Opened = videos.Values.Sum(count => count.Opened);
            row.CanTrust = videos.Values.Any(count => count.All > count.Opened);

            foreach (var category in archive.LiveCategories)
                if (Section == Section.All || parts.ContainsKey(category.Id)) wanted.Add(Row(category.Id, category.Name));
            if (archive.LiveCategories.Any() && parts.ContainsKey("")) wanted.Add(Row("", "Без категории"));

            CategoryRow Row(string id, string name)
            {
                var place = known.OfType<CategoryRow>().FirstOrDefault(row => row.ChatId == archive.ChatId && row.Id == id) ?? new CategoryRow(archive.ChatId, id);
                Fill(place, archive, name, id.Length == 0 ? Loose : EmblemOf(archive, id), parts.GetValueOrDefault(id) ?? new Tally());
                var (all, opened) = videos.GetValueOrDefault(id);
                (place.Opened, place.CanTrust) = (opened, all > opened);
                return place;
            }
        }
        Places.Become(wanted);
        RefreshSections(totals);
        NeedsInsurance = !engine.Options.Current.NoInsurance && engine.Catalog.All.Any(archive => archive.IsComplete && (archive.ReserveId == 0 || engine.Reserve.ViewOf(archive.ChatId).IsLost) && !(engine.TryPlace(archive.ChatId, out var info) && info is null));
        if (Place is null || !Places.Contains(Place)) Place = Places.FirstOrDefault(row => Place is not null && row.ChatId == Place.ChatId) ?? Places.FirstOrDefault();
    }

    private void Fill(PlaceRow row, Archive archive, string title, Emblem emblem, Tally tally)
    {
        (row.Title, row.Emblem, row.Author) = (title, emblem, "");
        row.Count = tally.Count == 0 ? "" : Words.Badge(tally.Count);
        if (tally.Last is not { } last)
        {
            (row.Time, row.Picture) = ("", null);
            row.Preview = archive.IsComplete ? "Пусто" : "Читаю каталог…";
            return;
        }
        var item = ModelOf(archive, last);
        row.Time = Words.Moment(item.Added, DateTime.Today);
        row.Preview = item.Preview;
        row.Picture = item.IsVisual ? item : null;
    }

    private void RefreshSections(int[] totals)
    {
        var hidden = engine.Options.Current.HiddenSections;
        Sections.Become([.. SectionTab.Names.Where(name => name.Section == Section.All || !hidden.Contains(name.Section)).Select(name => Sections.FirstOrDefault(tab => tab.Section == name.Section) ?? new SectionTab(name.Section, name.Title))]);
        foreach (var tab in Sections)
        {
            tab.Total = totals[(int)tab.Section];
            tab.IsActive = tab.Section == Section;
        }
        badges = (-1, 0, 0, Section.All);
        // Раздел, который сейчас открыт, убрали с полосы.
        if (hidden.Contains(Section)) Section = Section.All;
    }

    private void RefreshTip()
    {
        Tip = NeedsKeySaved && !isKeyLater ? Tip.Key : NeedsInsurance ? Tip.Insurance : null;
    }

    [RelayCommand]
    private void OpenTip()
    {
        if (Tip == Tip.Key) SaveKey();
        else if (Tip == Tip.Insurance) OpenInsurance();
    }

    [RelayCommand]
    private void HideTip()
    {
        if (Tip == Tip.Key) isKeyLater = true;
        else if (Tip == Tip.Insurance) SkipInsurance();
        RefreshTip();
    }

    /// <summary>Значок строки «Без категории»: решётка, как у общей темы в Telegram.</summary>
    private static Emblem Loose { get; } = new(Glyphs.Plain) { Name = "Без категории", Sign = "#" };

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

    /// <summary>Сколько ещё не отправлено в каждую группу, категорию и раздел.</summary>
    private void RefreshBadges()
    {
        var now = (engine.Outbox.Version, engine.Catalog.Version, Places.Count, Section);
        if (now == badges) return;
        badges = now;
        var places = new Dictionary<(long, string), int>();
        var sections = new int[Enum.GetValues<Section>().Length];
        foreach (var shipment in engine.Outbox.Items)
        {
            places[(shipment.ChatId, "*")] = places.GetValueOrDefault((shipment.ChatId, "*")) + 1;
            if (engine.Catalog.Find(shipment.ChatId) is not { } archive || !archive.Items.TryGetValue(shipment.About, out var held)) continue;
            var category = (shipment.ChatId, archive.CategoryOf(held.Card));
            places[category] = places.GetValueOrDefault(category) + 1;
            sections[(int)Section.All]++;
            sections[(int)ItemModel.SectionOf(held.Card)]++;
        }
        foreach (var row in Places) row.Badge = places.GetValueOrDefault(KeyOf(row)) is > 0 and var waiting ? Words.Badge(waiting) : "";
        foreach (var tab in Sections)
        {
            var waiting = sections[(int)tab.Section];
            (tab.IsWaiting, tab.Badge) = (waiting > 0, waiting > 0 ? Words.Badge(waiting) : tab.Total > 0 ? Words.Badge(tab.Total) : "");
        }
    }

    private void RefreshItems()
    {
        var today = DateTime.Today;
        var words = Words.Plain(Search).Split(' ', StringSplitOptions.RemoveEmptyEntries);
        // «2 января 2027» ищется как день, а не как три слова: двойка есть и в самом 2027.
        var day = Words.ParseDay(Search, today, out var anyYear);
        var (found, listed) = (new List<ItemModel>(), new List<ItemModel>());
        var alive = new HashSet<(long, string)>();
        var here = new int[Enum.GetValues<Section>().Length];
        foreach (var archive in engine.Catalog.All)
        {
            foreach (var held in archive.Items.Values)
            {
                alive.Add((archive.ChatId, held.Card.Id));
                var isHere = Place?.ChatId == archive.ChatId && (Place is not CategoryRow row || row.Id == archive.CategoryOf(held.Card));
                if (!isHere && words.Length == 0) continue;
                var kind = ItemModel.SectionOf(held.Card);
                if (isHere)
                {
                    here[(int)kind]++;
                    var links = held.Card.Comment.Length == 0 ? 0 : ModelOf(archive, held).Links.Count;
                    here[(int)Section.Links] += links;
                    if (kind == Gallery.Kind || links > 0 && Gallery.Kind == Section.Links) listed.Add(ModelOf(archive, held));
                }
                // Поиск, как и в Telegram, раздела не замечает и ищет везде.
                if (words.Length == 0 && Section != Section.All && Section != kind) continue;
                var item = ModelOf(archive, held);
                if (words.Length == 0 || (day is { } wanted ? item.IsFrom(wanted, anyYear) || item.Says(string.Join(' ', words)) : item.Has(words, today))) found.Add(item);
            }
        }
        foreach (var gone in items.Keys.Where(key => !alive.Contains(key)).ToList()) items.Remove(gone);
        if (IsFeed)
        {
            shown = [.. found.OrderBy(item => item.Added).ThenBy(item => item.Id, StringComparer.Ordinal)];
            Feed.Show(shown, NameOver, GroupsPictures, today);
            Rows.Clear();
        }
        else
        {
            shown = [.. found.OrderByDescending(item => item.Card.Created).ThenBy(item => item.Id, StringComparer.Ordinal)];
            Lay(today);
            Feed.Clear();
        }
        // Галерея остаётся открытой и в другой группе, если там есть что показать.
        if (listed.Count > 0) Gallery.Show(listed, Place, Sort, engine.Options.Current.SortBackwards, GalleryAsList, today);
        else if (Gallery.IsOpen) Gallery.Clear();
        Picked = Reachable.Count(item => item.IsPicked);

        var current = Place is null ? null : engine.Catalog.Find(Place.ChatId);
        Title = words.Length > 0 ? "Поиск" : Place?.Title ?? "";
        About = words.Length > 0 ? $"Найдено: {shown.Count}" : shown.Count == 0 ? current?.Title ?? "" : $"{Words.Items(shown.Count)}, {Words.Size(shown.Sum(item => item.Card.Size))}";
        Empty = shown.Count > 0 ? "" : words.Length > 0 ? "Ничего не нашлось" : current is null ? "" : !current.IsComplete ? "Читаю каталог…" : Section != Section.All && here.Any(count => count > 0) ? "В этом разделе здесь пусто" : "Здесь пока пусто.\nНапишите сообщение или перетащите сюда фото, видео\nи любые другие файлы" + (engine.Options.Current.Folders is null ? "." : ",\nили положите их в папку на компьютере.");
        CanAttach = words.Length == 0 && Place is not null;
        // Пока ищут, справа остаётся то, что было выбрано.
        if (words.Length == 0) Info.Show(Place, current, Place is null ? null : engine.TryPlace(Place.ChatId, out var info) ? info : null, here, About);
    }

    /// <summary>
    /// Чьё название поставить над сообщением. В группе видно, из какой оно категории, а внутри самой категории это и так
    /// понятно. Название группы не нужно нигде: оно стоит наверху.
    /// </summary>
    private Emblem? NameOver(ItemModel item) =>
        Place is ArchiveRow && engine.Catalog.Find(item.ChatId) is { } archive && archive.CategoryOf(item.Card) is { Length: > 0 } category ? EmblemOf(archive, category) : null;

    private ItemModel ModelOf(Archive archive, Held<ItemCard> held)
    {
        if (!items.TryGetValue((archive.ChatId, held.Card.Id), out var item)) items.Add((archive.ChatId, held.Card.Id), item = new ItemModel(loader, archive.ChatId, held.Card.Id));
        item.Show(held, archive.CategoryOf(held.Card) is { Length: > 0 } category ? archive.Categories[category].Card.Name : "");
        item.IsVeiled = engine.Options.Current.HideVideos && held.Card.Type == ItemType.Video;
        return item;
    }

    /// <summary>Всё, что сейчас на экране: лента или найденное, а рядом, может быть, галерея.</summary>
    private IEnumerable<ItemModel> Reachable => Gallery.IsOpen ? shown.Union(Gallery.Items) : shown;

    /// <summary>Найденное идёт строками от новых к старым, и над каждым месяцем его название.</summary>
    private void Lay(DateTime today)
    {
        var wanted = new List<object>();
        string? month = null;
        foreach (var item in shown)
        {
            var text = Words.Month(item.Card.Created.ToLocalTime().DateTime, today);
            if (text != month) wanted.Add(headings.TryGetValue(text, out var heading) ? heading : headings[text] = new HeadingRow { Text = text });
            month = text;
            wanted.Add(item);
        }
        Rows.Become(wanted);
    }

    private void RefreshStates()
    {
        // Между переменами меняется только то, что ещё отправляется. Остальные тысячи материалов не трогаем.
        var now = (engine.Catalog.Version, engine.Outbox.Version, engine.Uploader.TroubleVersion, shown, Gallery.Items);
        var isChanged = false;
        if (now != states)
        {
            states = now;
            leaving.Clear();
            var waiting = new Dictionary<string, Shipment>();
            foreach (var shipment in engine.Outbox.Items)
                foreach (var file in shipment.Files)
                    if (DocName.Parse(file.Name) is { } name) waiting[name.Id] = shipment;
            foreach (var item in Reachable)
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

    /// <summary>Отметки у видео, которым доверяют, и сколько уже скачано у того, что открывается сейчас.</summary>
    private void RefreshTrust()
    {
        var now = (engine.Trusted.Version, shown, Gallery.Items);
        if (now != trusts)
        {
            trusts = now;
            foreach (var item in Reachable) item.Trust = engine.Trusted.Find(item.Id) switch { null => Ui.Trust.None, { IsReady: true } => Ui.Trust.Open, _ => Ui.Trust.Wanted };
        }
        var view = engine.Trusted.View;
        if (opening?.Id != view.Id)
        {
            if (opening is not null) opening.TrustPart = 0;
            opening = view.Id.Length == 0 ? null : Reachable.FirstOrDefault(item => item.Id == view.Id);
        }
        if (opening is not null) opening.TrustPart = view.Fraction;
    }

    /// <summary>Архив запирается: на экране и в памяти ничего расшифрованного остаться не должно.</summary>
    public void Dispose()
    {
        closing.Cancel();
        saving.Stop();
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
        Info.Clear();
        Gallery.Clear();
        drafts.Clear();
        Typed = "";
        saving.Stop();
        items.Clear();
        leaving.Clear();
        shown = [];
        (states, trusts, opening) = (default, default, null);
    }

    // Слева

    [RelayCommand]
    private void OpenSection(Section to)
    {
        Section = to;
        IsDrawerOpen = false;
    }

    /// <summary>Строка в сведениях справа: «245 фотографий» открывает их плитками на месте самих сведений.</summary>
    [RelayCommand]
    private void OpenGallery(Section kind)
    {
        ClearPicked();
        Gallery.Kind = kind;
        Refresh();
    }

    /// <summary>Стрелка назад: снова видны сведения.</summary>
    [RelayCommand]
    public void CloseGallery()
    {
        if (!Gallery.IsOpen) return;
        ClearPicked();
        Gallery.Clear();
        Refresh();
    }

    [RelayCommand]
    private void ToggleInfo() => ShowsInfo = !ShowsInfo;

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
            Section = Section.All;
            Refresh();
            Place = Places.OfType<CategoryRow>().FirstOrDefault(known => known.ChatId == chatId && known.Id == id) ?? Place;
            return Task.CompletedTask;
        }));
    }

    /// <summary>Название и значок категории.</summary>
    [RelayCommand]
    private void ChangeCategory(PlaceRow? place)
    {
        if (place is not CategoryRow row || engine.Catalog.Find(row.ChatId) is not { } archive || !archive.Categories.TryGetValue(row.Id, out var held)) return;
        ask(new CategoryModel("Категория", "Сохранить", held.Card, row.Emblem, [.. archive.LiveCategories.Select(known => known.Name)],
            look => engine.ChangeCategory(row.ChatId, row.Id, card => card with { Name = look.Name, Icon = look.Icon }, look.Picture)));
    }

    [RelayCommand]
    private void RemoveCategory(PlaceRow? place)
    {
        if (place is CategoryRow { IsReal: true } row) ask(new QuestionModel($"Убрать категорию «{row.Title}»?",
        "Сами материалы останутся в архиве, просто без категории.", "Убрать", () => engine.ChangeCategory(row.ChatId, row.Id, card => card with { Gone = true })));
    }

    [RelayCommand]
    private void RemoveGroup(PlaceRow? place)
    {
        if (place is ArchiveRow row) ask(new QuestionModel($"Убрать «{row.Title}» из программы?",
        "В Telegram ничего не удалится. Когда добавите эту группу снова, каталог восстановится сам.", "Убрать", () =>
        {
            if (engine.Outbox.Items.Any(shipment => shipment.ChatId == row.ChatId)) throw new TdError(400, "В эту группу ещё не всё отправлено. Дождитесь конца отправки");
            engine.Catalog.Remove(row.ChatId);
            return Task.CompletedTask;
        }));
    }

    // Наверху справа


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
            Search = "";
            Feed.Reveal(day);
        }));
    }

    /// <summary>Находит материал в ленте: из поиска или галереи видно, что было рядом с ним.</summary>
    [RelayCommand]
    public void ShowInFeed(ItemModel item)
    {
        if (Place?.ChatId != item.ChatId || Place is CategoryRow row && row.Id != item.Card.Category) Place = Places.OfType<ArchiveRow>().FirstOrDefault(known => known.ChatId == item.ChatId) ?? Place;
        // На полосе слева выбраны, скажем, только видео, а в галерее нажали на снимок.
        if (Section != Section.All && Section != ItemModel.SectionOf(item.Card)) Section = Section.All;
        Search = "";
        Feed.Reveal(item.Id);
    }

    /// <summary>Порядок в галерее. Повторный выбор того же порядка разворачивает его.</summary>
    [RelayCommand]
    private void SortAs(SortBy sort)
    {
        engine.Options.Update(options => options with { Sort = sort, SortBackwards = Sort == sort && !options.SortBackwards });
        Refresh();
    }

    // Материалы

    /// <summary>Отправляет то, что набрано внизу. Длинный текст уходит несколькими сообщениями, как в Telegram.</summary>
    [RelayCommand]
    private void Send()
    {
        if (Place is not { } target || !HasTyped) return;
        try
        {
            engine.Write(target.ChatId, (target as CategoryRow)?.Id ?? "", Typed.Trim().ReplaceLineEndings("\n"));
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            ask(new NoteModel("Сообщение не отправлено", Messages.Of(e)));
            return;
        }
        Typed = "";
        Section = Section.All;
        Refresh();
        Sent?.Invoke();
    }

    /// <summary>Сообщение ушло: лента должна показать его, даже если её прокрутили вверх.</summary>
    public event Action? Sent;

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
    private void OpenItem(ItemModel item) => Open(item, shown);

    /// <summary>Нажали в галерее. Дальше листается она, а сообщение показывается на своём месте в ленте.</summary>
    [RelayCommand]
    private void OpenListed(ItemModel item)
    {
        if (item.IsNote && !IsPicking) ShowInFeed(item);
        else Open(item, Gallery.Items);
    }

    /// <param name="item">На что нажали.</param>
    /// <param name="around">Что лежит рядом: это можно листать и слушать подряд.</param>
    private void Open(ItemModel item, IReadOnlyList<ItemModel> around)
    {
        if (IsPicking) TogglePicked(item);
        // Нажатие на сообщение, как и в Telegram, ничего не открывает. А среди найденного его иначе не прочитать.
        else if (item.IsNote && IsFeed) return;
        else if (!item.IsMedia) Edit(item);
        else if (item.Card.Type == ItemType.Audio) Listen(item, around);
        else
        {
            var place = Videos.PlaceOf(item);
            Videos.Pause(true);
            if (item.Card.Type == ItemType.Video) Music?.Hold(true);
            Viewer = new ViewerModel(engine, this, [.. around.Where(known => known.Card.Type is ItemType.Photo or ItemType.Video)], item, place);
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
    private void Listen(ItemModel item, IReadOnlyList<ItemModel> around)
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
        var music = new MusicModel(engine, [.. around.Where(known => known.Card.Type == ItemType.Audio && known.State != ItemState.Missing)], item);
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
        Picked = Reachable.Count(known => known.IsPicked);
    }

    [RelayCommand]
    public void ClearPicked()
    {
        foreach (var item in Reachable) item.IsPicked = false;
        Picked = 0;
    }

    /// <summary>Пока открыта галерея, выбирают в ней.</summary>
    [RelayCommand]
    private void PickAll()
    {
        foreach (var item in Gallery.IsOpen && Gallery.Kind != Section.Links ? Gallery.Items : shown) item.IsPicked = true;
        Picked = Reachable.Count(item => item.IsPicked);
    }

    private IReadOnlyList<ItemModel> PickedItems => [.. Reachable.Where(item => item.IsPicked)];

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

    /// <summary>Круглая кнопка со стрелкой рядом с сообщением: в Telegram там «Переслать», а здесь обычная копия файла или текст.</summary>
    [RelayCommand]
    private void Share(MessageRow row)
    {
        if (row is TextRow note) Copy(note.Item);
        else Save(row.Items);
    }

    public void Copy(ItemModel item) => Copy(item.Comment, "Текст скопирован.");

    public void Copy(string text, string done)
    {
        try
        {
            Clipboard.SetText(text);
            tell(done, null);
        }
        catch (COMException)
        {
            tell("Не получилось скопировать: буфером обмена занята другая программа. Попробуйте ещё раз.", null);
        }
    }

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
        ask(new QuestionModel(chosen.Count == 1 && chosen[0].IsNote ? "Удалить сообщение из Telegram?" : chosen.Count == 1 ? $"Удалить «{chosen[0].Name}» из Telegram?" : $"Удалить {Words.Items(chosen.Count)} из Telegram?",
            "Зашифрованные файлы исчезнут из группы и со всех ваших устройств. Вернуть их будет нельзя." + (chosen.Any(item => engine.Folders.Holds(item.Id)) ? " Исходный файл из папки на компьютере уйдёт в Корзину." : ""), "Удалить", async () =>
            {
                foreach (var item in chosen) await engine.Erase(item.ChatId, item.Card);
                ClearPicked();
            }, dangerous: true));
    }

    // Открытые видео

    /// <summary>«Доверять этому видео»: оно скачается целиком и ляжет обычным файлом.</summary>
    public void Trust(ItemModel item)
    {
        if (item.CanTrust) TrustBoxes.Trust(engine, ask, item.ChatId, [item.Card], isWhole: false);
        Refresh();
    }

    /// <summary>«Больше не доверять»: открытый файл стирается сразу, в архиве всё остаётся.</summary>
    public async Task Distrust(ItemModel item)
    {
        var isOpen = item.Trust == Ui.Trust.Open;
        if (await engine.Trusted.Forget(video => video.Id == item.Id) is { Count: > 0 } stuck) ask(new NoteModel("Файл пока на месте", TrustBoxes.Explain(stuck, "Закройте её, и МедиаСейф сотрёт файл сам.")));
        else if (isOpen) tell("Открытый файл удалён. В архиве видео осталось.", null);
        Refresh();
    }

    public void ShowOpened(ItemModel item)
    {
        if (engine.Trusted.Find(item.Id) is { IsReady: true } video) Links.Show(video.Path);
    }

    /// <summary>«Доверять всем видео» в группе или категории.</summary>
    [RelayCommand]
    private void TrustAll(PlaceRow? row)
    {
        if ((row ?? Place) is not { } place || engine.Catalog.Find(place.ChatId) is not { } archive) return;
        TrustBoxes.Trust(engine, ask, place.ChatId, [.. archive.Items.Values.Select(held => held.Card)
            .Where(card => card.Type == ItemType.Video && IsIn(place, archive, card) && engine.Trusted.Find(card.Id) is null && (archive.HasOriginal(card) || engine.Originals.IsHere(card)))
            .OrderByDescending(card => card.AddedAt)], isWhole: true);
    }

    /// <summary>«Удалить открытые видео» в группе или категории.</summary>
    [RelayCommand]
    private void EraseOpened(PlaceRow? row)
    {
        if ((row ?? Place) is not { } place || engine.Catalog.Find(place.ChatId) is not { } archive) return;
        ask(TrustBoxes.Erase(engine, video => video.ChatId == place.ChatId && archive.Items.TryGetValue(video.Id, out var held) && IsIn(place, archive, held.Card)));
    }

    private static bool IsIn(PlaceRow place, Archive archive, ItemCard card) => place is not CategoryRow row || row.Id == archive.CategoryOf(card);

    // Меню сбоку

    [RelayCommand]
    private void ToggleDrawer() => IsDrawerOpen = !IsDrawerOpen;

    [RelayCommand]
    private void OpenSettings()
    {
        IsDrawerOpen = false;
        ask(new OptionsModel(engine, themes, ask, chatId => EmblemOf(engine.Catalog.Find(chatId)!)));
    }

    [RelayCommand]
    private void OpenPapers()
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

    [RelayCommand]
    private void LinkPhone()
    {
        IsDrawerOpen = false;
        ask(new LinkModel(engine));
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

    /// <summary>Открывает группу в обычном Telegram.</summary>
    [RelayCommand]
    private static void OpenTelegram(PlaceRow? row)
    {
        if (row is not null) Links.Telegram(row.ChatId);
    }

    [RelayCommand]
    private void OpenUpdate()
    {
        if (engine.Updates.Found is { } release) ask(new UpdateModel(engine, release));
    }

    [RelayCommand]
    private void ShowAbout()
    {
        IsDrawerOpen = false;
        ask(NoteModel.About());
    }

    [RelayCommand]
    private void ShowPrivacy()
    {
        IsDrawerOpen = false;
        ask(new PrivacyModel());
    }

    [RelayCommand]
    private void Lock()
    {
        SaveTyped();
        engine.Lock();
    }
}
