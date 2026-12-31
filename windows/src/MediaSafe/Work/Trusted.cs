using System.Collections.Immutable;
using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Serialization;
using MediaSafe.Crypto;
using MediaSafe.Files;
using MediaSafe.Media;
using MediaSafe.Storage;
using MediaSafe.Telegram;
using MediaSafe.Vault;

namespace MediaSafe.Work;

/// <summary>Видео, которому доверяют: оно лежит на диске обычным файлом или вот-вот там окажется.</summary>
public sealed record TrustedVideo
{
    public required long ChatId { get; set; }
    public required string Id { get; set; }

    /// <summary>Где лежит или будет лежать открытый файл.</summary>
    public required string Path { get; set; }

    public required long Size { get; set; }

    /// <summary>Файл готов: скачан, расшифрован и проверен до конца.</summary>
    public bool IsReady { get; set; }

    /// <summary>Метка диска, на который записан файл. По ней видно, что подключён тот же самый диск, а не другой с той же буквой.</summary>
    public string Disk { get; set; } = "";

    /// <summary>Ему больше не доверяют, но файл ещё не стёрт. Программа помнит о нём, пока он не исчезнет.</summary>
    public bool IsDoomed { get; set; }
}

public sealed record TrustedBook
{
    public ImmutableArray<TrustedVideo> Videos { get; set; } = [];

    /// <summary>При закрытии программа о них спросила, и пользователь решил оставить.</summary>
    public bool IsKept { get; set; }
}

[JsonSerializable(typeof(TrustedBook))]
internal sealed partial class TrustedJson : JsonSerializerContext;

/// <summary>Чем кончилась попытка стереть открытый файл.</summary>
public enum Erasing
{
    Done,

    /// <summary>Файл держит другая программа. Он сотрётся, когда его отпустят.</summary>
    Busy,

    /// <summary>Диска с файлом сейчас нет. Файл сотрётся, когда диск подключат.</summary>
    Away,

    /// <summary>Файл изменили не мы. В нём может быть работа пользователя, поэтому он остаётся на месте.</summary>
    Changed,
}

/// <summary>Диска, на который видео записывается, сейчас нет.</summary>
public sealed class DiskAwayException() : IOException("Диск не подключён");

/// <summary>Чем занята очередь.</summary>
/// <param name="Id">Какое видео скачивается сейчас. Пусто, если никакое.</param>
/// <param name="Fraction">Какая его часть готова.</param>
/// <param name="Left">Сколько ещё не готово вместе с ним.</param>
/// <param name="Trouble">Почему дело встало.</param>
public sealed record TrustView(string Id, double Fraction, int Left, Exception? Trouble)
{
    public static TrustView Idle { get; } = new("", 0, 0, null);
}

/// <summary>
/// Открытые видео: те, которым пользователь сказал доверять. Они лежат обычными файлами в отдельной папке, внутри неё
/// в папке группы, а в той в папке категории. Плеер берёт их оттуда, и ждать не приходится.
///
/// Программа помнит каждый файл, который написала сама, и стирает только их: в выбранной папке может лежать и чужое. Забывает
/// она о файле, только когда убедилась, что его больше нет: занятый или лежащий на отключённом диске сотрётся позже.
/// Список зашифрован средствами Windows, а не ключом архива, поэтому стереть открытое можно и при запертом архиве.
/// </summary>
public sealed class Trusted
{
    /// <summary>Недописанный файл.</summary>
    private const string Unfinished = ".part";

    /// <summary>Столько места на диске должно остаться после всего.</summary>
    private const long Spare = 512L << 20;

    /// <summary>Так Windows говорит, что место кончилось.</summary>
    private const int DiskFull = unchecked((int)0x80070070);

    private static readonly TimeSpan Pause = TimeSpan.FromSeconds(20), Rest = TimeSpan.FromMinutes(5);

    private readonly string path;
    private readonly ICipher cipher;
    private readonly OptionsStore options;
    private readonly KeyStore keys;
    private readonly Catalog catalog;
    private readonly Saver saver;
    private readonly Cache cache;
    private readonly Bell bell;
    private readonly TimeProvider time;
    private readonly Lock gate = new();
    private TrustedBook book;
    private ImmutableDictionary<string, TrustedVideo> known;

    /// <summary>Что пишется прямо сейчас, как это остановить и чего дождаться, прежде чем стирать.</summary>
    private (string Id, CancellationTokenSource Turn, TaskCompletionSource Done)? current;

    /// <summary>Что стирается прямо сейчас по просьбе пользователя.</summary>
    private readonly HashSet<string> erasing = [];

    /// <summary>С какими в этот раз не вышло. Очередь вернётся к ним, когда попробует остальные.</summary>
    private readonly HashSet<string> later = [];

    private volatile TrustView view = TrustView.Idle;
    private volatile bool isHeld;
    private bool isWritten = true;
    private DateTimeOffset nextSweep;
    private int version;

    /// <param name="path">Где лежит список.</param>
    /// <param name="usual">Где лежат сами видео, пока не выбрали другое место.</param>
    /// <param name="cipher">Чем список зашифрован.</param>
    /// <param name="options">Настройки: в них выбранная папка.</param>
    /// <param name="keys">Ключ архива.</param>
    /// <param name="catalog">Каталог.</param>
    /// <param name="saver">Расшифровывает и пишет файлы.</param>
    /// <param name="cache">Зашифрованные копии: у открытого видео они лишние.</param>
    /// <param name="time">Часы.</param>
    public Trusted(string path, string usual, ICipher cipher, OptionsStore options, KeyStore keys, Catalog catalog, Saver saver, Cache cache, TimeProvider time)
    {
        (this.path, Usual, this.cipher, this.options, this.keys, this.catalog, this.saver, this.cache, this.time) = (path, usual, cipher, options, keys, catalog, saver, cache, time);
        bell = new Bell(time);
        book = Read(path, cipher);
        // Готовое, которого на месте нет, стёрли сами. А дописанное, но не отмеченное, на самом деле готово.
        book = book with { Videos = [.. book.Videos.Where(video => !video.IsReady || !IsGone(video)).Select(video => IsWhole(video) ? video with { IsReady = true } : video)] };
        WasLeft = !book.IsKept && book.Videos.Any(video => !video.IsDoomed && IsOnDisk(video));
        // Программа закрылась, не спросив, а начать не успела: без спроса и не начинает. Остальное лежит на отключённом диске или ждёт, пока его сотрут.
        if (!book.IsKept && !WasLeft) book = book with { Videos = [.. book.Videos.Where(video => video.IsReady || video.IsDoomed)] };
        known = book.Videos.ToImmutableDictionary(video => video.Id);
        // Если программа снова исчезнет внезапно, в следующий раз она спросит.
        if (book.IsKept) Keep(book with { IsKept = false });
        // Пока на вопрос не ответили, ничего нового не открывается.
        isHeld = WasLeft;
    }

    /// <summary>Прошлый раз кончился внезапно, и открытые видео остались на диске без спроса.</summary>
    public bool WasLeft { get; private set; }

    /// <summary>Растёт, когда меняется список.</summary>
    public int Version => Volatile.Read(ref version);

    public TrustView View => view;

    /// <summary>Место для новых открытых видео.</summary>
    public string Root => options.Current.TrustedRoot is { Length: > 0 } chosen ? chosen : Usual;

    /// <summary>То же место, если его не меняли.</summary>
    public string Usual { get; }

    /// <summary>Для тестов: сколько места на диске.</summary>
    internal long? Room { get; set; }

    public IReadOnlyCollection<TrustedVideo> All
    {
        get
        {
            lock (gate) return book.Videos;
        }
    }

    /// <summary>Сколько видео лежит открытыми и сколько они занимают. Начатые и те, что стереть пока не вышло, тоже в счёт.</summary>
    public (int Count, long Size) OnDisk
    {
        get
        {
            var files = All.Where(IsOnDisk).ToList();
            return (files.Count, files.Sum(video => video.IsReady ? video.Size : LengthOf(video.Path + Unfinished)));
        }
    }

    /// <summary>Что известно о видео с таким номером. Null, если ему не доверяют.</summary>
    public TrustedVideo? Find(string id)
    {
        lock (gate) return known.GetValueOrDefault(id) is { IsDoomed: false } video ? video : null;
    }

    /// <summary>Видео лежит на диске сейчас или стоит в очереди. Те, что остались на отключённом диске, не в счёт.</summary>
    public static bool IsHere(TrustedVideo video) => !video.IsReady || IsOnDisk(video);

    /// <summary>Открытый файл для плеера. Null, если его нет, он не дописан или подменён файлом другого размера.</summary>
    public Stream? TryOpen(ItemCard card)
    {
        if (Find(card.Id) is not { IsReady: true } video) return null;
        try
        {
            // Стереть файл можно и пока он играет.
            var file = new FileStream(video.Path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete, 1 << 16, FileOptions.RandomAccess);
            if (file.Length == card.Size) return file;
            file.Dispose();
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            Look();
        }
        return null;
    }

    /// <summary>Замечает файлы, которые стёрли мимо программы.</summary>
    public void Look()
    {
        var gone = All.Where(video => video.IsReady && IsGone(video)).Select(video => video.Id).ToHashSet();
        if (gone.Count == 0) return;
        lock (gate) Keep(book with { Videos = [.. book.Videos.Where(video => !video.IsReady || !gone.Contains(video.Id))] });
    }

    /// <summary>Сколько места не хватает на диске, чтобы открыть эти видео. Ноль, если хватает.</summary>
    public long Lacking(IReadOnlyCollection<ItemCard> cards) => Lacking(Root, cards.Sum(card => card.Size), cards.Select(card => Math.Min(card.Size, card.Part)).DefaultIfEmpty().Max());

    /// <param name="place">На какой диск писать.</param>
    /// <param name="bytes">Сколько ещё писать.</param>
    /// <param name="passing">Пока часть видео скачивается, её зашифрованная копия лежит рядом.</param>
    private long Lacking(string place, long bytes, long passing) => Math.Max(0, bytes + passing + Spare - Free(place));

    /// <summary>Сколько свободно на диске, где лежат новые открытые видео.</summary>
    public long Free() => Free(Root);

    /// <summary>У сетевой папки свободное место не узнать, и тогда помехи нет.</summary>
    private long Free(string place)
    {
        if (Room is { } room) return room;
        try
        {
            return new DriveInfo(System.IO.Path.GetPathRoot(System.IO.Path.GetFullPath(place))!).AvailableFreeSpace;
        }
        catch (Exception e) when (e is IOException or ArgumentException or UnauthorizedAccessException)
        {
            return long.MaxValue / 2;
        }
    }

    /// <summary>Ставит видео в очередь: каждое скачается целиком и ляжет обычным файлом.</summary>
    public void Trust(long chatId, IEnumerable<ItemCard> cards)
    {
        if (catalog.Find(chatId) is not { } archive) return;
        lock (gate)
        {
            // Передумали раньше, чем файл стёрся.
            var back = cards.Select(card => card.Id).Where(id => known.TryGetValue(id, out var video) && video.IsDoomed).ToHashSet();
            if (back.Count > 0) Keep(book with { Videos = [.. book.Videos.Select(video => back.Contains(video.Id) ? video with { IsDoomed = false } : video)] });
            var taken = book.Videos.Select(video => video.Path).ToHashSet(StringComparer.OrdinalIgnoreCase);
            var added = new List<TrustedVideo>();
            foreach (var card in cards.Where(card => card.Type == ItemType.Video && !known.ContainsKey(card.Id)))
            {
                var folder = System.IO.Path.Combine(Root, FolderNames.ForFolder(archive.Title));
                if (archive.CategoryOf(card) is { Length: > 0 } category) folder = System.IO.Path.Combine(folder, FolderNames.ForFolder(archive.Categories[category].Card.Name));
                // Файл должен открываться как видео, что бы ни стояло в его названии.
                var extension = System.IO.Path.GetExtension(card.Name);
                var isKnown = Kinds.Extensions(ItemType.Video).Contains(extension, StringComparer.OrdinalIgnoreCase);
                var name = FolderNames.ForFolder(isKnown ? System.IO.Path.GetFileNameWithoutExtension(card.Name) : card.Name);
                var place = FreePlace(folder, name, isKnown ? extension : ".mp4", taken);
                taken.Add(place);
                added.Add(new TrustedVideo { ChatId = chatId, Id = card.Id, Path = place, Size = card.Size });
            }
            if (added.Count > 0) Keep(book with { Videos = [.. book.Videos, .. added] });
        }
        Retry();
    }

    /// <summary>Перестаёт доверять: файлы стираются, очередь сокращается.</summary>
    /// <param name="which">Каким именно.</param>
    /// <returns>Файлы, которые остались на месте, и почему.</returns>
    public async Task<IReadOnlyList<(string Path, Erasing Why)>> Forget(Func<TrustedVideo, bool> which)
    {
        HashSet<string> victims;
        var writing = Task.CompletedTask;
        lock (gate)
        {
            victims = [.. book.Videos.Where(which).Select(video => video.Id)];
            if (victims.Count == 0) return [];
            // Пометка ставится сразу: очередь за них уже не возьмётся, а если программа сейчас исчезнет, она дотрёт их потом.
            Keep(book with { Videos = [.. book.Videos.Select(video => victims.Contains(video.Id) ? video with { IsDoomed = true } : video)] });
            erasing.UnionWith(victims);
            if (current is { } now && victims.Contains(now.Id))
            {
                now.Turn.Cancel();
                writing = now.Done.Task;
            }
        }
        try
        {
            // Недописанный файл сотрётся, только когда его отпустят. А дописаться он мог как раз в эту секунду.
            await writing.ConfigureAwait(false);
            return await Task.Run(() => Sweep(victims)).ConfigureAwait(false);
        }
        finally
        {
            lock (gate) erasing.ExceptWith(victims);
            bell.Ring();
        }
    }

    /// <summary>Стирает помеченное. То, что стереть не вышло, остаётся помеченным.</summary>
    private List<(string Path, Erasing Why)> Sweep(IReadOnlySet<string> which)
    {
        var ended = All.Where(video => video.IsDoomed && which.Contains(video.Id)).Select(video => (video.Id, video.Path, Why: Erase(video))).ToList();
        lock (gate)
        {
            var gone = ended.Where(one => one.Why is Erasing.Done or Erasing.Changed).Select(one => one.Id).ToHashSet();
            // Пока файл стирали, видео могли снова начать доверять. Тогда оно скачается ещё раз.
            if (gone.Count > 0) Keep(book with { Videos = [.. book.Videos.Where(video => !video.IsDoomed || !gone.Contains(video.Id)).Select(video => gone.Contains(video.Id) ? video with { IsReady = false } : video)] });
        }
        return [.. ended.Where(one => one.Why != Erasing.Done).Select(one => (one.Path, one.Why))];
    }

    /// <summary>Дотирает то, что не вышло стереть сразу. Правда, если что-то ещё осталось.</summary>
    private bool SweepRest()
    {
        HashSet<string> rest;
        lock (gate) rest = [.. book.Videos.Where(video => video.IsDoomed && !erasing.Contains(video.Id)).Select(video => video.Id)];
        if (rest.Count == 0) return false;
        if (time.GetUtcNow() < nextSweep) return true;
        var stuck = Sweep(rest).Where(one => one.Why != Erasing.Changed).ToList();
        // Диск могут не подключать неделями, и спрашивать о нём часто незачем.
        nextSweep = time.GetUtcNow() + (stuck.Any(one => one.Why == Erasing.Busy) ? Pause : Rest);
        return stuck.Count > 0;
    }

    /// <summary>Останавливает очередь. То, что уже открыто, остаётся.</summary>
    public Task CancelQueue() => Forget(video => !video.IsReady);

    /// <summary>Программу закрывают, и пользователь решил оставить открытое. Незаконченное продолжится в следующий раз.</summary>
    public void Leave()
    {
        lock (gate) if (!book.Videos.IsEmpty) Keep(book with { IsKept = true });
    }

    /// <summary>На вопрос о том, что осталось с прошлого раза, ответили.</summary>
    public void Resume()
    {
        (WasLeft, isHeld) = (false, false);
        bell.Ring();
    }

    /// <summary>Группа переехала в запасную.</summary>
    public void Move(long from, long to)
    {
        lock (gate)
            if (book.Videos.Any(video => video.ChatId == from)) Keep(book with { Videos = [.. book.Videos.Select(video => video.ChatId == from ? video with { ChatId = to } : video)] });
    }

    /// <summary>Попробовать снова: появилась связь или освободилось место.</summary>
    public void Retry()
    {
        view = view with { Trouble = null };
        bell.Ring();
    }

    /// <summary>Архив заперли или открыли. Пока он заперт, расшифровывать нечем и незачем.</summary>
    public void OnLock()
    {
        lock (gate)
            if (keys.State != LockState.Open) current?.Turn.Cancel();
        bell.Ring();
    }

    /// <summary>Открывает видео по одному, пока очередь не опустеет.</summary>
    public async Task Run(CancellationToken stop)
    {
        var failed = 0;
        var trouble = TrustView.Idle;
        while (!stop.IsCancellationRequested)
        {
            var isLittered = SweepRest();
            if (Next() is { } next)
            {
                if (await Open(next.Video, next.Card, stop).ConfigureAwait(false)) continue;
                // С этим пока не выходит, но остальные ждать его не должны.
                (trouble, _) = (view, later.Add(next.Video.Id));
                // Если не вышло с тремя подряд, дело, скорее всего, не в них.
                if (++failed % 3 == 0 && await bell.Wait(Pause, stop).ConfigureAwait(false)) later.Clear();
                continue;
            }
            var isStuck = later.Count > 0 && keys.State == LockState.Open;
            view = isStuck ? trouble with { Left = Left() } : TrustView.Idle;
            // Сразу после запуска каталог может быть неполным, и материалы из очереди в нём ещё не нашлись.
            await bell.Wait(isStuck || isLittered || keys.State == LockState.Open && Left() > 0 ? Pause : Rest, stop).ConfigureAwait(false);
            later.Clear();
            failed = 0;
        }
    }

    private (TrustedVideo Video, ItemCard Card)? Next()
    {
        if (keys.State != LockState.Open || !catalog.IsOpen || isHeld) return null;
        foreach (var video in All)
            if (video is { IsReady: false, IsDoomed: false } && !later.Contains(video.Id) && catalog.Find(video.ChatId)?.Items.GetValueOrDefault(video.Id)?.Card is { } card) return (video, card);
        return null;
    }

    /// <returns>Ложь, если сейчас продолжать бесполезно и надо подождать.</returns>
    private async Task<bool> Open(TrustedVideo video, ItemCard card, CancellationToken stop)
    {
        using var turn = CancellationTokenSource.CreateLinkedTokenSource(stop);
        var done = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        try
        {
            lock (gate)
            {
                // Ему могли как раз перестать доверять, а архив запереть.
                if (known.GetValueOrDefault(video.Id) is not { IsDoomed: false } || keys.State != LockState.Open) return true;
                // Пока видео стояло в очереди, на его месте появился чужой файл.
                if (File.Exists(video.Path)) video = Rename(video);
                current = (video.Id, turn, done);
            }
            // Не записав, что здесь появится открытый файл, начинать его нельзя: после сбоя о нём никто бы не вспомнил.
            lock (gate)
            {
                if (!isWritten) Keep(book);
                if (!isWritten) throw new IOException("Список открытых видео не записался", DiskFull);
            }
            // На месте прежнего диска может быть другой. Начатое осталось на прежнем, и ждать надо его.
            if (IsAway(video)) throw new DiskAwayException();
            if (Lacking(video.Path, card.Size - LengthOf(video.Path + Unfinished), Math.Min(card.Size, card.Part)) > 0) throw new IOException("На диске не хватает места", DiskFull);
            Show(0);
            Prepare(System.IO.Path.GetDirectoryName(video.Path)!);
            var disk = DiskOf(video.Path);
            lock (gate) Keep(book with { Videos = [.. book.Videos.Select(one => one.Id == video.Id ? one with { Disk = disk } : one)] });
            await saver.Save(video.ChatId, card, video.Path, Show, turn.Token, isPatient: true).ConfigureAwait(false);
            // Если ему в эту секунду перестали доверять, пометка на нём остаётся, и готовый файл сотрётся.
            lock (gate) Keep(book with { Videos = [.. book.Videos.Select(one => one.Id == video.Id ? one with { IsReady = true, Size = card.Size } : one)] });
            // Зашифрованные копии того же самого больше не нужны.
            for (var part = 0; part < card.Parts; part++) cache.Forget(DocName.Data(card.Id, part));
            return true;
        }
        catch (OperationCanceledException)
        {
            return true;
        }
        catch (Exception e) when (e is SealBrokenException || e is TdError { Code: 404 })
        {
            // Открыть его нельзя, и остальным оно мешать не должно.
            ErrorLog.Write("Открытое видео", e);
            lock (gate) Keep(book with { Videos = [.. book.Videos.Select(one => one.Id == video.Id ? one with { IsDoomed = true } : one)] });
            Sweep(new HashSet<string> { video.Id });
            return true;
        }
        catch (Exception e) when (e is TdError or IOException or UnauthorizedAccessException or InvalidOperationException)
        {
            view = new TrustView(video.Id, view.Fraction, Left(), e);
            return false;
        }
        finally
        {
            lock (gate) current = null;
            done.TrySetResult();
        }

        void Show(double fraction) => view = new TrustView(video.Id, fraction, Left(), null);
    }

    private int Left() => All.Count(video => video is { IsReady: false, IsDoomed: false });

    private static string FreePlace(string folder, string name, string extension, IReadOnlySet<string> taken)
    {
        return Place(FolderNames.Free(name, one => taken.Contains(Place(one)) || File.Exists(Place(one)) || File.Exists(Place(one) + Unfinished)));

        string Place(string one) => System.IO.Path.Combine(folder, one + extension);
    }

    private TrustedVideo Rename(TrustedVideo video)
    {
        var taken = book.Videos.Select(one => one.Path).ToHashSet(StringComparer.OrdinalIgnoreCase);
        var next = video with { Path = FreePlace(System.IO.Path.GetDirectoryName(video.Path)!, System.IO.Path.GetFileNameWithoutExtension(video.Path), System.IO.Path.GetExtension(video.Path), taken) };
        // Начатое не переезжает: проще скачать его заново, чем разбираться, чей это кусок.
        File.Delete(video.Path + Unfinished);
        Keep(book with { Videos = [.. book.Videos.Select(one => one.Id == video.Id ? next : one)] });
        return next;
    }

    /// <summary>Поиск Windows не должен запоминать, что внутри. Вложенные папки перенимают это от главной, поэтому сначала она.</summary>
    private static void Prepare(string folder)
    {
        if (FoldersOf(folder).LastOrDefault() is { } top && !Directory.Exists(top))
            File.SetAttributes(top, Directory.CreateDirectory(top).Attributes | FileAttributes.NotContentIndexed);
        Directory.CreateDirectory(folder);
    }

    /// <summary>Папки, которые программа завела сама, снизу вверх: последней идёт та, которую она сама и назвала.</summary>
    private static List<string> FoldersOf(string folder)
    {
        var folders = new List<string>();
        for (var one = folder; one is not null; one = System.IO.Path.GetDirectoryName(one))
        {
            folders.Add(one);
            if (string.Equals(System.IO.Path.GetFileName(one), AppPaths.OpenedName, StringComparison.OrdinalIgnoreCase)) return folders;
        }
        return [];
    }

    private static bool IsOnDisk(TrustedVideo video) => (video.IsReady && File.Exists(video.Path) || File.Exists(video.Path + Unfinished)) && !IsAway(video);

    /// <summary>Программа исчезла между последним байтом и отметкой о нём: файл целый, хотя в списке он ещё не готов.</summary>
    private static bool IsWhole(TrustedVideo video) =>
        !video.IsReady && video.Disk.Length > 0 && LengthOf(video.Path) == video.Size && !File.Exists(video.Path + Unfinished) && !IsAway(video);

    /// <summary>Файла нет, хотя диск на месте: его стёрли мимо программы.</summary>
    private static bool IsGone(TrustedVideo video) => !File.Exists(video.Path) && !IsAway(video);

    /// <summary>Диска, на который записан файл, сейчас нет. На его месте может быть и другой.</summary>
    private static bool IsAway(TrustedVideo video) => DiskOf(video.Path) is var now && (now.Length == 0 || video.Disk.Length > 0 && now != video.Disk);

    /// <summary>Метка диска, на котором лежит путь. Пусто, если такого диска нет.</summary>
    private static string DiskOf(string file)
    {
        for (var folder = System.IO.Path.GetDirectoryName(file); folder is not null; folder = System.IO.Path.GetDirectoryName(folder))
            if (Native.FolderId(folder) is { } id) return id[..id.IndexOf(':')];
        return "";
    }

    private static long LengthOf(string file) => new FileInfo(file) is { Exists: true } found ? found.Length : 0;

    /// <summary>Стирает файл мимо Корзины, а за ним опустевшие папки, которые программа сама и завела.</summary>
    private static Erasing Erase(TrustedVideo video)
    {
        var isChanged = false;
        try
        {
            if (IsAway(video)) return Erasing.Away;
            // Файл с таким же именем мог появиться и без программы, пока её видео ещё стояло в очереди.
            if (video.IsReady && new FileInfo(video.Path) is { Exists: true } file)
            {
                isChanged = file.Length != video.Size;
                if (!isChanged) Delete(file.FullName);
            }
            Delete(video.Path + Unfinished);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            return Erasing.Busy;
        }
        if (isChanged) return Erasing.Changed;
        try
        {
            // Непустую папку Windows стереть не даст.
            foreach (var empty in FoldersOf(System.IO.Path.GetDirectoryName(video.Path)!)) Directory.Delete(empty);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            // Там ещё что-то лежит.
        }
        return Erasing.Done;

        static void Delete(string file)
        {
            if (!File.Exists(file)) return;
            File.SetAttributes(file, FileAttributes.Normal);
            File.Delete(file);
        }
    }

    /// <summary>
    /// Для удаления программы, когда её самой уже не будет: сколько открытых видео лежит на диске.
    /// </summary>
    /// <param name="path">Где лежит список.</param>
    /// <param name="cipher">Чем он зашифрован.</param>
    /// <param name="erase">Стереть их и сказать, сколько стереть не вышло.</param>
    public static int CountLeft(string path, ICipher cipher, bool erase)
    {
        var videos = Read(path, cipher).Videos.Where(IsOnDisk).ToList();
        return erase ? videos.Count(video => Erase(video) != Erasing.Done) : videos.Count;
    }

    private static TrustedBook Read(string path, ICipher cipher)
    {
        try
        {
            if (File.Exists(path) && cipher.Unprotect(File.ReadAllBytes(path)) is { } open) return JsonSerializer.Deserialize(open, TrustedJson.Default.TrustedBook) ?? new TrustedBook();
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or JsonException or CryptographicException)
        {
            ErrorLog.Write("Список открытых видео", e);
        }
        return new TrustedBook();
    }

    /// <summary>Запоминает и записывает список. Пустой не хранится вовсе.</summary>
    private void Keep(TrustedBook next)
    {
        book = next;
        known = next.Videos.ToImmutableDictionary(video => video.Id);
        Interlocked.Increment(ref version);
        try
        {
            if (next.Videos.IsEmpty) File.Delete(path);
            else SafeFile.Write(path, cipher.Protect(JsonSerializer.SerializeToUtf8Bytes(next, TrustedJson.Default.TrustedBook)));
            isWritten = true;
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            isWritten = false;
            ErrorLog.Write("Список открытых видео", e);
        }
    }
}
