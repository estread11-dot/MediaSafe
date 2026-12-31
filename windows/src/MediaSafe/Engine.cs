using System.Collections.Concurrent;
using System.Diagnostics;
using MediaSafe.Crypto;
using MediaSafe.Media;
using MediaSafe.Papers;
using MediaSafe.Storage;
using MediaSafe.Telegram;
using MediaSafe.Vault;
using MediaSafe.Work;

namespace MediaSafe;

/// <summary>Вся программа без окна: замок, каталог, отправка и чтение архива.</summary>
public sealed class Engine
{
    private static readonly TimeSpan CloseTime = TimeSpan.FromSeconds(8);
    private static readonly TimeSpan SaveEvery = TimeSpan.FromSeconds(2);
    private static readonly TimeSpan LookEvery = TimeSpan.FromMinutes(10);

    /// <summary>Как часто просматривать всю группу целиком, чтобы заметить удалённое на других устройствах.</summary>
    private static readonly TimeSpan CheckEvery = TimeSpan.FromHours(24), CheckSmallEvery = TimeSpan.FromHours(1);

    /// <summary>В группе с таким числом файлов это несколько секунд.</summary>
    private const int SmallArchive = 3000;

    private readonly CancellationTokenSource stopping = new();
    private readonly ConcurrentDictionary<long, ChatInfo?> places = new();
    private readonly ConcurrentDictionary<long, DateTimeOffset> checkedAt = new();
    private readonly TimeProvider time;
    private readonly Bell looking;
    private readonly Lock turning = new();
    private Task work = Task.CompletedTask;
    private int placesVersion;
    private volatile bool isResumed;

    /// <param name="partSize">Размер части оригинала. Другой нужен только тестам.</param>
    /// <param name="cost">Тяжесть подбора пароля. Другая нужна только тестам.</param>
    /// <param name="updates">Откуда узнавать о новых версиях. Другое нужно только тестам и учебному режиму.</param>
    public Engine(AppPaths paths, ITdTransport transport, IMediaProbe probe, ICipher cipher, TimeProvider time, long partSize = SealedFormat.PartSize, PasswordCost? cost = null, Func<OptionsStore, Updates>? updates = null)
    {
        this.time = time;
        looking = new Bell(time);
        ErrorLog.Open(paths.Errors);
        Options = new OptionsStore(paths.Options);
        Secrets = new SecretStore(paths.Secrets, cipher);
        Keys = new KeyStore(paths.Key, cipher, cost);
        Catalog = new Catalog(paths.Catalog);
        Typed = new TypedStore(paths.Typed, Keys);
        Cache = new Cache(paths.Cache, () => Options.Current.CacheLimit);
        Outbox = new Outbox(paths.Queue, cipher);
        var td = new TdClient(transport);
        var system = Environment.OSVersion.Version.Build >= 22000 ? "Windows 11" : "Windows 10";
        Account = new Account(td, Secrets, paths.Account, new DeviceInfo(system, "", AppInfo.Version), time);
        Chats = new Chats(td);
        Depot = new Depot(td, Account, Chats);
        Uploader = new Uploader(Outbox, Account, Depot, Cache, time);
        Synchronizer = new Synchronizer(Catalog, Keys, Depot, Cache);
        Twins = new Twins(Catalog, Outbox, Account, Depot, time);
        Packer = new Packer(Keys, Outbox, Catalog, Cache, Twins, probe, () => Account.ServerNow, partSize);
        Originals = new Originals(Keys, Catalog, Outbox, Cache, Depot);
        Importer = new Importer(Keys, Packer, Twins, Outbox, new Ledger(paths.Import));
        Saver = new Saver(Originals);
        Trusted = new Trusted(paths.Trusted, paths.Opened, cipher, Options, Keys, Catalog, Saver, Cache, time);
        Reserve = new Reserve(Catalog, Account, Chats, Depot, Synchronizer, time);
        Updates = updates?.Invoke(Options) ?? new Updates(paths.Update, Options, time);
        Folders = new Folders(this, new FolderBook(paths.Folders), time);
        Folders.Follow();
        Papers = new Wallpapers(Options, new PaperStore(paths.Papers, cipher), new Backgrounds(td, Account));

        Uploader.Posted += Synchronizer.Note;
        Uploader.Posted += Twins.Note;
        Uploader.Posted += Reserve.Note;
        Outbox.Removed += Uploader.Drop;
        Synchronizer.Noted += looking.Ring;
        Synchronizer.Noted += Reserve.Wake;
        Synchronizer.Returned += (chatId, message) => Depot.Delete(chatId, [message]).Watch("Запоздалый файл удалённого материала");
        Synchronizer.OriginalsGone += DropEdits;
        Account.State.Changed += _ => looking.Ring();
        Account.Online.Changed += _ => looking.Ring();
        Options.Changed += _ => Task.Run(Cache.Trim).Watch("Кеш");
        Options.Changed += _ => Folders?.Wake();
        Chats.AutoDeleteChanged += (chatId, seconds) =>
        {
            if (places.TryGetValue(chatId, out var known) && known is not null) Place(chatId, known with { AutoDelete = seconds });
        };
        Chats.LookChanged += chatId =>
        {
            if (Catalog.Find(chatId) is not null) Task.Run(() => Try(async () =>
            {
                var info = await Chats.Find(chatId).ConfigureAwait(false);
                Place(chatId, info);
                await Meet(info).ConfigureAwait(false);
            })).Watch("Вид группы");
        };
        Keys.Changed += _ => OnLock();
    }

    /// <summary>
    /// Каталог живёт в памяти, только пока архив открыт. Запереть его могут в ту же секунду, когда
    /// открывают, поэтому смотрим не на то, что случилось, а на то, что есть сейчас.
    /// </summary>
    private void OnLock()
    {
        lock (turning)
        {
            using var key = Keys.Lease();
            if (key is null && Catalog.IsOpen)
            {
                Synchronizer.Rest();
                Catalog.Close();
            }
            else if (key is not null && !Catalog.IsOpen)
            {
                isResumed = false;
                Catalog.Open(key);
                Synchronizer.Recall(Outbox);
            }
        }
        looking.Ring();
        Folders?.Wake();
        Trusted.OnLock();
    }

    public OptionsStore Options { get; }
    public SecretStore Secrets { get; }
    public KeyStore Keys { get; }

    /// <summary>Недописанные сообщения.</summary>
    public TypedStore Typed { get; }

    public Catalog Catalog { get; }
    public Cache Cache { get; }
    public Outbox Outbox { get; }
    public Account Account { get; }
    public Chats Chats { get; }
    public IDepot Depot { get; }
    public Uploader Uploader { get; }
    public Synchronizer Synchronizer { get; }
    public Twins Twins { get; }
    public Packer Packer { get; }
    public Originals Originals { get; }
    public Importer Importer { get; }
    public Saver Saver { get; }

    /// <summary>Видео, которые лежат на диске обычными файлами.</summary>
    public Trusted Trusted { get; }

    /// <summary>Новые версии программы.</summary>
    public Updates Updates { get; }

    public Wallpapers Papers { get; }
    public Reserve Reserve { get; }
    public Folders Folders { get; }

    /// <summary>Что известно о группе по последней сверке. Null, если пользователя в ней больше нет.</summary>
    public bool TryPlace(long chatId, out ChatInfo? info) => places.TryGetValue(chatId, out info);

    /// <summary>Растёт, когда о группах узнаётся что-то новое.</summary>
    public int PlacesVersion => Volatile.Read(ref placesVersion);

    private void Place(long chatId, ChatInfo? info)
    {
        if (places.TryGetValue(chatId, out var known) && known == info) return;
        places[chatId] = info;
        Interlocked.Increment(ref placesVersion);
    }

    public void Start()
    {
        Account.Start();
        work = Task.WhenAll(
            Task.Run(() => Uploader.Run(stopping.Token)),
            Task.Run(() => Follow(stopping.Token)),
            Task.Run(() => FetchPapers(stopping.Token)),
            Task.Run(() => Reserve.Run(stopping.Token)),
            Task.Run(() => Folders.Run(stopping.Token)),
            Task.Run(() => Trusted.Run(stopping.Token)),
            Task.Run(() => Updates.Run(stopping.Token)),
            Task.Run(() => SaveCatalog(stopping.Token)));
    }

    /// <summary>Запирает архив: ключ стирается, каталог забывается. Отправка продолжается.</summary>
    public void Lock() => Keys.Lock();

    /// <summary>Посмотреть группы прямо сейчас.</summary>
    public void Look() => looking.Ring();

    /// <summary>Видео или звук для плеера: открытый файл, если ему доверяют, а иначе расшифровка по ходу дела.</summary>
    public Stream Play(long chatId, ItemCard item) => Trusted.TryOpen(item) ?? Originals.Open(chatId, item);

    /// <summary>Добавляет группу в программу. Читается она с этой минуты, не раньше.</summary>
    public void Connect(ChatInfo chat)
    {
        Place(chat.Id, chat);
        Catalog.Add(new Archive { ChatId = chat.Id, Title = chat.Title, IsChannel = chat.IsChannel });
        Save();
        Look();
    }

    /// <summary>
    /// Код, по которому телефон подключится сам. Null, если пароль архива не подошёл: его спрашивают, чтобы код не
    /// достался тому, кто подошёл к открытому компьютеру.
    /// </summary>
    public async Task<string?> Link(string password)
    {
        if (!await Task.Run(() => Keys.IsRight(password)).ConfigureAwait(false)) return null;
        var secrets = Secrets.Current;
        var groups = Catalog.All.Select(archive => new LinkedGroup(archive.ChatId, archive.Title, archive.IsChannel)).ToList();
        return Keys.Link(new LinkInfo(secrets.ApiId, secrets.ApiHash, await Account.Phone().ConfigureAwait(false), groups), password);
    }

    /// <summary>Меняет название, категорию, комментарий или дату. Оригинал заново не отправляется.</summary>
    /// <exception cref="TdError">Прежнюю карточку не удалось прочитать, а вместе с ней пропала бы миниатюра.</exception>
    public async Task Edit(long chatId, string id, Func<ItemCard, ItemCard> change, CancellationToken stop = default)
    {
        if (Catalog.Find(chatId)?.Items.GetValueOrDefault(id) is not { } held) return;
        var thumb = held.Card.Thumb == 0 ? [] : await Synchronizer.ThumbOf(chatId, held.File, stop).ConfigureAwait(false);
        if (thumb.Length != held.Card.Thumb) throw new TdError(0, "Карточка не читается");
        // Пока карточка скачивалась, её могли исправить на другом устройстве.
        var card = Catalog.Find(chatId)?.Items.GetValueOrDefault(id)?.Card ?? held.Card;
        var next = change(card);
        if (next != card) Packer.Send(chatId, next, thumb);
    }

    /// <summary>Отправляет текстовое сообщение. В Telegram, как и всё остальное, попадает только шифр. Длинное делится на несколько.</summary>
    public void Write(long chatId, string category, string text)
    {
        foreach (var part in ItemCard.PartsOf(text)) Packer.Write(chatId, category, part);
    }

    /// <summary>Новая категория. Пустая категория тоже видна на всех устройствах.</summary>
    /// <param name="chatId">Группа.</param>
    /// <param name="name">Название.</param>
    /// <param name="icon">Эмодзи на кружке. Null — первая буква.</param>
    /// <param name="picture">Картинка вместо эмодзи, маленький JPEG. Пустая, если её нет.</param>
    public string AddCategory(long chatId, string name, string? icon = null, byte[]? picture = null)
    {
        var card = new CategoryCard { Id = DocName.NewId(), Name = name, Icon = icon, Order = Catalog.Find(chatId)?.LiveCategories.Select(known => known.Order).DefaultIfEmpty(-1).Max() + 1 ?? 0 };
        Packer.Send(chatId, card, picture ?? []);
        return card.Id;
    }

    /// <summary>Меняет название, значок или картинку категории.</summary>
    /// <param name="chatId">Группа.</param>
    /// <param name="id">Категория.</param>
    /// <param name="change">Что поменять.</param>
    /// <param name="picture">Новая картинка. Пустая — убрать, null — оставить прежнюю.</param>
    /// <param name="stop">Прекратить.</param>
    /// <exception cref="TdError">Прежнюю карточку не удалось прочитать, а вместе с ней пропала бы картинка.</exception>
    public async Task ChangeCategory(long chatId, string id, Func<CategoryCard, CategoryCard> change, byte[]? picture = null, CancellationToken stop = default)
    {
        if (Catalog.Find(chatId)?.Categories.GetValueOrDefault(id) is not { } held) return;
        if (picture is null && held.Card.Thumb > 0 && !change(held.Card).Gone)
        {
            picture = await Synchronizer.ThumbOf(chatId, held.File, stop).ConfigureAwait(false);
            if (picture.Length != held.Card.Thumb) throw new TdError(0, "Карточка не читается");
        }
        var card = Catalog.Find(chatId)?.Categories.GetValueOrDefault(id)?.Card ?? held.Card;
        var next = change(card);
        if (next != card || picture is not null && picture.Length != card.Thumb) Packer.Send(chatId, next, picture ?? []);
    }

    /// <summary>Узнаёт название и логотип группы. Они хранятся в каталоге, поэтому видны и без связи.</summary>
    private async Task Meet(ChatInfo? info)
    {
        if (info is null || Catalog.Find(info.Id) is not { } archive) return;
        Catalog.Change(info.Id, known => known.Title == info.Title ? known : known with { Title = info.Title });
        if (archive.FaceKey == info.PhotoKey) return;
        var picture = info.PhotoFile == 0 ? "" : Convert.ToBase64String(await Account.Download(info.PhotoFile).ConfigureAwait(false));
        Catalog.Change(info.Id, known => known with { Face = picture, FaceKey = info.PhotoKey });
    }

    /// <summary>
    /// Страховка от случайного удаления: заводит запасную закрытую группу. Дальше в неё копируется каждый файл.
    /// О запасной группе знают все устройства с этим архивом.
    /// </summary>
    public async Task Insure(long chatId)
    {
        if (Catalog.Find(chatId) is not { } archive || archive.ReserveId != 0 && !Reserve.ViewOf(chatId).IsLost) return;
        var reserve = await Chats.CreateReserve(archive.Title).ConfigureAwait(false);
        Catalog.Change(chatId, known => known with { Copies = known.Copies.Clear() });
        Packer.Send(chatId, new ReserveCard { Id = ReserveCard.Only, Chat = reserve.Id }, []);
        await Reserve.Begin(chatId).ConfigureAwait(false);
    }

    /// <summary>Отключает страховку. Сама запасная группа остаётся в Telegram.</summary>
    public void Uninsure(long chatId)
    {
        if (Catalog.Find(chatId) is { Reserve.Card: var card, ReserveId: not 0 }) Packer.Send(chatId, card with { Gone = true }, []);
    }

    /// <summary>Материалы, которых в запасной группе ещё нет: вместе с основной они пропали бы.</summary>
    public IReadOnlyList<ItemCard> NotCopied(long chatId)
    {
        if (Catalog.Find(chatId) is not { ReserveId: not 0 } archive) return [];
        var queued = Outbox.Items.Where(shipment => shipment.ChatId == chatId).SelectMany(shipment => shipment.Files).Select(file => file.Name).ToHashSet();
        return [.. archive.Items.Values.Select(held => held.Card).Where(card => Enumerable.Range(0, card.Parts).Select(part => DocName.Data(card.Id, part).ToString()).Any(name => !archive.Copies.ContainsKey(name) && !queued.Contains(name)))];
    }

    /// <summary>
    /// Группу удалили целиком. Архив переезжает в запасную: она становится основной, а для неё заводится новая
    /// запасная. Ничего не скачивается и не загружается.
    /// </summary>
    /// <exception cref="TdError">Запасной группы тоже нет, или нет связи.</exception>
    public async Task Rescue(long chatId)
    {
        if (Catalog.Find(chatId) is not { ReserveId: not 0 and var reserve }) return;
        if (!await Reserve.Look(chatId).ConfigureAwait(false) || Catalog.Find(chatId) is not { } archive) throw new TdError(400, "Chat not found");
        await Chats.Promote(reserve, archive.Title).ConfigureAwait(false);
        Importer.Move(chatId, reserve);
        Outbox.Move(chatId, reserve);
        Trusted.Move(chatId, reserve);
        // Прежняя группа не принимала файлы, и отправка сделала перерыв. В новую можно сразу.
        Uploader.Retry();
        var queued = Outbox.Items.Where(shipment => shipment.ChatId == reserve).SelectMany(shipment => shipment.Files).Select(file => file.Name).ToHashSet();
        bool IsKept(string file) => archive.Copies.ContainsKey(file) || queued.Contains(file);
        // Последние карточки могли не успеть скопироваться, хотя сами материалы уже там. Такие отправим заново.
        var late = new List<(Card Card, byte[] Picture)>();
        foreach (var held in archive.Items.Values.Where(held => !IsKept(held.File) && Enumerable.Range(0, held.Card.Parts).All(part => IsKept(DocName.Data(held.Card.Id, part).ToString())))) late.Add((held.Card, await PictureOf(held.File).ConfigureAwait(false)));
        foreach (var held in archive.Categories.Values.Where(held => !IsKept(held.File) && !held.Card.Gone)) late.Add((held.Card, await PictureOf(held.File).ConfigureAwait(false)));
        Catalog.Move(chatId, archive with
        {
            // У запасной группы логотипа нет, поэтому остаётся прежний, пока ей не поставят свой.
            ChatId = reserve, FaceKey = "", Files = archive.Copies, Copies = archive.Copies.Clear(), Reserve = null, Newest = 0, IsComplete = false,
            // Прежние карточки прочитаются снова: среди них могут быть те, что теперь действуют.
            Old = archive.Old.Clear(),
            Items = archive.Items.RemoveRange(archive.Items.Where(item => !IsKept(item.Value.File)).Select(item => item.Key)),
            Categories = archive.Categories.RemoveRange(archive.Categories.Where(item => !IsKept(item.Value.File)).Select(item => item.Key)),
        });
        foreach (var (card, picture) in late) Packer.Send(reserve, card, picture);
        places.TryRemove(chatId, out _);
        Save();
        if (await Chats.Find(reserve).ConfigureAwait(false) is { } info) Place(reserve, info);
        Look();
        // Другое устройство могло восстановить этот архив раньше. Тогда новая запасная группа у него уже есть.
        if (await Synchronizer.Sync(reserve, whole: true, CancellationToken.None).ConfigureAwait(false)) await Synchronizer.ReadCards(CancellationToken.None).ConfigureAwait(false);
        await Insure(reserve).ConfigureAwait(false);

        // Без миниатюры материал всё равно откроется, а вот без карточки его не найти.
        async Task<byte[]> PictureOf(string file)
        {
            try
            {
                return await Synchronizer.ThumbOf(chatId, file, CancellationToken.None).ConfigureAwait(false);
            }
            catch (TdError)
            {
                return [];
            }
        }
    }

    /// <summary>Стирает материал из Telegram вместе со всеми его карточками. Вернуть его будет нельзя.</summary>
    /// <exception cref="TdError">Удалить не получилось. Материал тогда остаётся на месте целиком.</exception>
    public async Task Erase(long chatId, ItemCard item)
    {
        if (Catalog.Find(chatId) is not { } archive) return;
        // Прежние карточки помнят старые названия, поэтому стираем и их.
        var names = Enumerable.Range(0, item.Parts).Select(part => DocName.Data(item.Id, part).ToString())
            .Concat(archive.Old.Where(old => old.Value == item.Id).Select(old => old.Key)).ToHashSet();
        if (archive.Items.TryGetValue(item.Id, out var held)) names.Add(held.File);
        var waiting = Outbox.Items.Where(shipment => shipment.ChatId == chatId && shipment.About == item.Id).ToList();
        names.UnionWith(waiting.SelectMany(shipment => shipment.Files).Select(file => file.Name));
        // О частях недогруженного видео, которые уже ушли, знает только очередь.
        var messages = names.Where(archive.Files.ContainsKey).Select(name => archive.Files[name]).Concat(MessagesOf(waiting)).ToHashSet();
        // Часть могла и дойти, а ответ об этом потеряться. Тогда её надо поискать в самой группе.
        var tried = waiting.SelectMany(shipment => shipment.Files.Where(file => file is { Tried: true, MessageId: 0 }).Select(file => (Name: DocName.Parse(file.Name)!.Value, shipment.Created))).ToList();
        if ((messages.Count > 0 || tried.Count > 0 || archive.ReserveId != 0) && !Account.Online.Value) throw new TdError(0, "Нет связи");
        foreach (var (name, created) in tried)
            if (await Depot.Find(chatId, name, created).ConfigureAwait(false) is { } found) messages.Add(found.MessageId);
        await Reserve.Forget(chatId, names, async () =>
        {
            messages.UnionWith(Synchronizer.DoublesOf(chatId, names));
            if (messages.Count > 0) await Depot.Delete(chatId, messages).ConfigureAwait(false);
            // С этой минуты всё, что ещё придёт в группу от этого материала, стирается само.
            Synchronizer.Bury(item.Id, names);
        }).ConfigureAwait(false);
        // Пока удаляли, с другого устройства могла прийти правка. Её карточка тоже не нужна.
        if (Catalog.Find(chatId) is { } fresh)
        {
            names.UnionWith(fresh.Old.Where(old => old.Value == item.Id).Select(old => old.Key));
            if (fresh.Items.TryGetValue(item.Id, out var edited)) names.Add(edited.File);
            Synchronizer.Bury(item.Id, names);
        }
        // Пока удаляли, могло уйти что-то ещё. То, что уходит прямо сейчас, остановит сама отправка.
        // Исходный файл из папки помечаем раньше, чем он пропадёт из очереди: иначе папка приняла бы его за новый.
        foreach (var source in waiting.Select(shipment => shipment.Source).OfType<SourceFile>()) Folders.Discard(source);
        Folders.Discard(item.Id);
        var left = waiting.Select(shipment => Outbox.Remove(shipment.Id)).OfType<Shipment>().ToList();
        var arrived = Catalog.Find(chatId)?.Files ?? archive.Files;
        var late = MessagesOf(left).Concat(names.Where(arrived.ContainsKey).Select(name => arrived[name])).Except(messages).ToList();
        foreach (var name in names) if (DocName.Parse(name) is { } known) Cache.Forget(known);
        await Trusted.Forget(video => video.Id == item.Id).ConfigureAwait(false);
        Catalog.Change(chatId, known => known with { Items = known.Items.Remove(item.Id), Files = known.Files.RemoveRange(names), Old = known.Old.RemoveRange(names) });
        if (late.Count > 0) await Depot.Delete(chatId, late).ConfigureAwait(false);

        static IEnumerable<long> MessagesOf(IEnumerable<Shipment> shipments) => shipments.SelectMany(shipment => shipment.Files).Select(file => file.MessageId).Where(message => message != 0);
    }

    /// <summary>Материал удалили на другом устройстве. Правка, которая здесь ещё ждёт отправки, вернула бы его пустым.</summary>
    private void DropEdits(long chatId, IReadOnlySet<string> items)
    {
        var edits = Outbox.Items.Where(shipment => shipment.ChatId == chatId && items.Contains(shipment.About) && shipment.Files.All(file => DocName.Parse(file.Name) is { IsCard: true })).ToList();
        if (edits.Count == 0) return;
        foreach (var edit in edits) Outbox.Remove(edit.Id);
        Catalog.Change(chatId, archive => archive with { Items = archive.Items.RemoveRange(edits.Select(edit => edit.About)) });
    }

    /// <summary>Закрывает программу. Недогруженное продолжится при следующем запуске.</summary>
    public async Task Stop()
    {
        await stopping.CancelAsync().ConfigureAwait(false);
        await Task.WhenAny(Task.WhenAll(work, Importer.Leave()), Task.Delay(CloseTime, time)).ConfigureAwait(false);
        Keys.Lock();
        await Account.Close(CloseTime).ConfigureAwait(false);
        Account.EraseCache();
    }

    /// <summary>Для тестов: программа исчезла, ничего не успев доделать.</summary>
    internal async Task Vanish()
    {
        await stopping.CancelAsync().ConfigureAwait(false);
        await Task.WhenAny(Task.WhenAll(work, Importer.Leave()), Task.Delay(CloseTime, time)).ConfigureAwait(false);
    }

    /// <summary>Пока архив открыт и есть связь, следит за выбранными группами. Остальные чаты не читает.</summary>
    private async Task Follow(CancellationToken stop)
    {
        var met = new HashSet<long>();
        var last = DateTimeOffset.MinValue;
        var wasRung = true;
        while (!stop.IsCancellationRequested)
        {
            if (!Catalog.IsOpen) met.Clear();
            else if (Account.State.Value is SignIn.Ready && Account.Online.Value)
            {
                var now = time.GetUtcNow();
                var due = now - last > LookEvery;
                foreach (var archive in Catalog.All)
                    // Беда с одной группой не должна мешать остальным.
                    if ((due || !met.Contains(archive.ChatId)) && await Try(() => Visit(archive, now, stop)).ConfigureAwait(false)) met.Add(archive.ChatId);
                if (due) last = now;
                await Try(() => Synchronizer.ReadCards(stop)).ConfigureAwait(false);
                await Try(() => Resume(when: met.Count > 0)).ConfigureAwait(false);
            }
            // Связи давно нет, и ждать её с шифрованием незачем.
            else await Try(() => Resume(when: !wasRung)).ConfigureAwait(false);
            wasRung = await looking.Wait(TimeSpan.FromSeconds(30), stop).ConfigureAwait(false);
        }
    }

    /// <summary>После входа узнаёт у Telegram, какие есть обои. До входа и без связи видно то, что уже на диске.</summary>
    private async Task FetchPapers(CancellationToken stop)
    {
        for (var pause = TimeSpan.FromMinutes(1); ; pause *= 4)
        {
            try
            {
                await Account.State.When(state => state is SignIn.Ready, stop).ConfigureAwait(false);
                await Papers.Refresh(stop).ConfigureAwait(false);
                return;
            }
            catch (OperationCanceledException)
            {
                return;
            }
            catch (Exception e)
            {
                if (e is not TdError error || !Refusal.IsConnection(error)) ErrorLog.Write("Обои", e);
            }
            await Task.Delay(pause, time, stop).ConfigureAwait(ConfigureAwaitOptions.SuppressThrowing);
        }
    }

    /// <summary>
    /// Продолжает добавлять файлы, на которых программу закрыли. Сначала полезно посмотреть в группы: часть
    /// этих файлов могла в них уже попасть.
    /// </summary>
    private Task Resume(bool when)
    {
        if (!when || isResumed || !Catalog.IsOpen) return Task.CompletedTask;
        isResumed = true;
        Importer.Resume();
        return Task.CompletedTask;
    }

    /// <returns>Ложь, если просмотреть группу до конца не вышло.</returns>
    private async Task<bool> Visit(Archive archive, DateTimeOffset now, CancellationToken stop)
    {
        var chatId = archive.ChatId;
        var info = await Chats.Find(chatId).ConfigureAwait(false);
        Place(chatId, info);
        if (info is null) return true;
        await Try(() => Meet(info)).ConfigureAwait(false);
        var before = checkedAt.GetValueOrDefault(chatId, Options.Current.CheckedAt);
        var whole = now - before > (archive.Files.Count < SmallArchive ? CheckSmallEvery : CheckEvery);
        if (!await Synchronizer.Sync(chatId, whole, stop).ConfigureAwait(false)) return false;
        if (!whole) return true;
        checkedAt[chatId] = now;
        // После перезапуска отсчёт пойдёт от группы, которую не проверяли дольше всех.
        var oldest = Catalog.All.Select(known => checkedAt.GetValueOrDefault(known.ChatId)).DefaultIfEmpty().Min();
        if (oldest > Options.Current.CheckedAt) Options.Update(options => options with { CheckedAt = oldest });
        return true;
    }

    private static Task<bool> Try(Func<Task> work) => Try(async () =>
    {
        await work().ConfigureAwait(false);
        return true;
    });

    private static async Task<bool> Try(Func<Task<bool>> work)
    {
        try
        {
            return await work().ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
        }
        catch (Exception e)
        {
            if (e is not TdError error || !Refusal.IsConnection(error)) ErrorLog.Write("Чтение архива", e);
        }
        return false;
    }

    /// <summary>Пишет каталог на диск вскоре после каждой перемены.</summary>
    private async Task SaveCatalog(CancellationToken stop)
    {
        var pause = SaveEvery;
        while (!stop.IsCancellationRequested)
        {
            await Task.Delay(pause, time, stop).ConfigureAwait(ConfigureAwaitOptions.SuppressThrowing);
            var start = Stopwatch.GetTimestamp();
            Save();
            // Каталог в десятки тысяч материалов пишется небыстро. Терять в нём нечего, так что можно и пореже.
            pause = Stopwatch.GetElapsedTime(start) * 20 is var rest && rest > SaveEvery ? rest : SaveEvery;
        }
    }

    private void Save()
    {
        try
        {
            Catalog.Save();
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            // Каталог восстановится по карточкам, поэтому это не беда.
            ErrorLog.Write("Каталог", e);
        }
    }
}

public static class AppInfo
{
    public const string Name = "МедиаСейф";

    public static string Version { get; } = typeof(AppInfo).Assembly.GetName().Version!.ToString(3);
}
