using System.Collections.Concurrent;
using System.Collections.Immutable;
using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Serialization;
using MediaSafe.Crypto;
using MediaSafe.Files;
using MediaSafe.Storage;
using MediaSafe.Telegram;
using MediaSafe.Vault;

namespace MediaSafe.Work;

/// <summary>Чья это папка. Пустая категория — папка самой группы.</summary>
public sealed record FolderLink
{
    public required long ChatId { get; set; }
    public string Category { get; set; } = "";

    /// <summary>Имя папки.</summary>
    public required string Folder { get; set; }

    /// <summary>Номер папки на диске: по нему узнаётся переименованная.</summary>
    public string? FolderId { get; set; }

    /// <summary>Как категория называлась, когда папку сверяли в последний раз.</summary>
    public string Name { get; set; } = "";
}

[JsonSerializable(typeof(ImmutableArray<FolderLink>))]
internal sealed partial class FolderJson : JsonSerializerContext;

/// <summary>Помнит, какая папка чья. На диске эта запись зашифрована ключом архива.</summary>
public sealed class FolderBook(string path)
{
    private static readonly byte[] Bound = "mediasafe/v1/folders"u8.ToArray();

    internal ImmutableArray<FolderLink> Read(ArchiveKey archive)
    {
        if (!File.Exists(path)) return [];
        var key = archive.For(KeyPurpose.Catalog);
        try
        {
            return JsonSerializer.Deserialize(Opener.Open(File.ReadAllBytes(path), key, Bound), FolderJson.Default.ImmutableArrayFolderLink);
        }
        catch (Exception e) when (e is SealBrokenException or JsonException or IOException or UnauthorizedAccessException)
        {
            ErrorLog.Write("Папки", e);
            return [];
        }
        finally
        {
            CryptographicOperations.ZeroMemory(key);
        }
    }

    internal void Write(ArchiveKey archive, ImmutableArray<FolderLink> links)
    {
        var key = archive.For(KeyPurpose.Catalog);
        try
        {
            SafeFile.Write(path, Sealer.Seal(JsonSerializer.SerializeToUtf8Bytes(links, FolderJson.Default.ImmutableArrayFolderLink), key, Bound));
        }
        finally
        {
            CryptographicOperations.ZeroMemory(key);
        }
    }
}

/// <summary>
/// Папки на компьютере. У каждой группы своя папка, а в ней по папке на категорию. Файл, который туда положили, сам
/// шифруется и уходит в Telegram, а потом убирается. Порядок всегда один: зашифровать, проверить, что расшифровывается,
/// отправить, убедиться, что в группе всё на месте, и только тогда убрать исходный.
/// </summary>
public sealed class Folders(Engine engine, FolderBook book, TimeProvider time)
{
    /// <summary>Файл не меняется столько времени, значит, докопировался.</summary>
    public static readonly TimeSpan QuietTime = TimeSpan.FromSeconds(3);

    /// <summary>Столько ждём, пока новой папке дадут имя, и только потом заводим категорию.</summary>
    public static readonly TimeSpan NamingTime = TimeSpan.FromSeconds(10);

    private static readonly TimeSpan Idle = TimeSpan.FromSeconds(30), Soon = TimeSpan.FromSeconds(1), TroubleTime = TimeSpan.FromMinutes(10);

    /// <summary>Исходный файл, который пора убрать.</summary>
    /// <param name="Messages">Сообщения, в которых лежит материал. Пустые у повтора: он уже был в архиве.</param>
    /// <param name="Item">Номер материала. Пустой, если материал удалили из архива и файл больше не нужен.</param>
    private sealed record Leftover(long ChatId, SourceFile File, string Item, ImmutableArray<long> Messages, DateTimeOffset NotBefore = default);

    private readonly Bell bell = new(time);
    private readonly RootWatcher watcher = new();
    private readonly ConcurrentDictionary<string, Leftover> leftovers = new(StringComparer.OrdinalIgnoreCase);
    private readonly ConcurrentDictionary<string, (long Size, DateTime Changed, DateTimeOffset Until)> troubles = new(StringComparer.OrdinalIgnoreCase);
    private readonly Dictionary<string, (long Size, DateTime Changed, DateTimeOffset Since)> seen = new(StringComparer.OrdinalIgnoreCase);
    private readonly Dictionary<string, DateTimeOffset> firstSeen = new(StringComparer.OrdinalIgnoreCase);

    /// <summary>Категории, которым только что дали имя по папке. Новое название доходит до каталога не сразу.</summary>
    private readonly Dictionary<string, DateTimeOffset> renamed = [];

    private ImmutableArray<FolderLink> links = [];
    private int session = -1;
    private int waiting;

    /// <summary>Убирает файл. Подменяется только в тестах: им незачем складывать мусор в настоящую Корзину.</summary>
    internal Func<string, FileStamp, bool, EraseResult> Eraser { get; set; } = Files.Eraser.Erase;

    /// <summary>Пользователь остановил шифрование: пока он сам не продолжит, папки не трогаем.</summary>
    public bool IsPaused { get; private set; }

    /// <summary>Главной папки нет на месте: её удалили, или отключён диск.</summary>
    public bool IsRootMissing { get; private set; }

    /// <summary>Сколько файлов лежит в папках и ждёт, когда архив откроют.</summary>
    public int Waiting => Volatile.Read(ref waiting);

    public void Wake() => bell.Ring();

    public void Pause(bool pause)
    {
        IsPaused = pause;
        Wake();
    }

    /// <summary>Подписывается на всё, от чего зависит работа. Вызывается один раз.</summary>
    internal void Follow()
    {
        watcher.Changed += Wake;
        engine.Uploader.Finished += shipment =>
        {
            if (shipment.Source is not { } source) return;
            leftovers[source.Path] = new Leftover(shipment.ChatId, source, shipment.About, [.. shipment.Files.Select(file => file.MessageId)]);
            Wake();
        };
        engine.Importer.Handled += OnHandled;
    }

    private void OnHandled(ImportJob job, Twin? twin, Exception? trouble)
    {
        var stamp = job.Stamp!.Value;
        if (trouble is not null || twin is { IsSure: false }) troubles[job.Path] = (stamp.Size, stamp.Changed, time.GetUtcNow() + (trouble is null ? Idle : TroubleTime));
        // Такой же файл в архиве уже есть. Второй раз он не нужен, и из папки его можно убрать.
        else if (twin is not null) leftovers[job.Path] = new Leftover(job.ChatId, new SourceFile(job.Path, stamp), twin.Id, []);
        Wake();
    }

    public async Task Run(CancellationToken stop)
    {
        while (!stop.IsCancellationRequested)
        {
            var pause = Idle;
            try
            {
                pause = await Step(stop).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
            }
            catch (Exception e)
            {
                if (e is not TdError error || !Refusal.IsConnection(error)) ErrorLog.Write("Папки", e);
            }
            await bell.Wait(pause, stop).ConfigureAwait(false);
        }
        watcher.Dispose();
    }

    /// <summary>Один обход. Возвращает, когда посмотреть снова.</summary>
    internal async Task<TimeSpan> Step(CancellationToken stop)
    {
        await Sweep(stop).ConfigureAwait(false);
        if (engine.Options.Current.Folders is not { } settings)
        {
            IsRootMissing = false;
            return Idle;
        }
        IsRootMissing = !Directory.Exists(settings.Root);
        if (IsRootMissing) return Idle;
        watcher.Follow(settings.Root);
        using var key = engine.Keys.Lease();
        if (key is null || !engine.Catalog.IsOpen)
        {
            // Имён папок без ключа не узнать, но посчитать файлы можно.
            Volatile.Write(ref waiting, Scanner.Files(settings.Root, deep: true).Count(file => !leftovers.ContainsKey(file.Path) && !IsQueued(file.Path)));
            return Idle;
        }
        Volatile.Write(ref waiting, 0);
        if (session != engine.Catalog.Session)
        {
            links = book.Read(key);
            session = engine.Catalog.Session;
        }
        if (!IsCatalogReady()) return Soon;
        var before = links;
        Adopt();
        var isUnsettled = Tidy(settings.Root);
        if (!links.SequenceEqual(before)) book.Write(key, links);
        if (!IsPaused) isUnsettled |= Take(settings.Root);
        return isUnsettled || !leftovers.IsEmpty ? Soon : Idle;
    }

    /// <summary>Папка категории или группы на диске. Null, если папок ещё нет.</summary>
    public string? PathOf(long chatId, string category)
    {
        if (engine.Options.Current.Folders is not { } settings || Home(chatId) is not { } home) return null;
        var place = Path.Combine(settings.Root, home.Folder);
        return category.Length > 0 && Link(chatId, category) is { } link ? Path.Combine(place, link.Folder) : place;
    }

    private FolderLink? Home(long chatId) => Link(chatId, "");
    private FolderLink? Link(long chatId, string category) => links.FirstOrDefault(link => link.ChatId == chatId && link.Category == category);
    private static bool IsSame(string one, string other) => string.Equals(one, other, StringComparison.OrdinalIgnoreCase);

    private void Put(FolderLink link) => links = [.. links.Where(known => known.ChatId != link.ChatId || known.Category != link.Category), link];

    /// <summary>Пока каталог читается, категорий может не хватать: папки показались бы лишними, а файлы попали бы не туда.</summary>
    private bool IsCatalogReady() => engine.Synchronizer.View.Left == 0 && engine.Catalog.All.All(archive => archive.IsComplete || engine.TryPlace(archive.ChatId, out var info) && info is null);

    /// <summary>
    /// Архив переехал в запасную группу, а папки записаны ещё за прежней. Узнаём их по категориям: номера у них
    /// случайные и при переезде не меняются. Если категорий не было, остаётся название.
    /// </summary>
    private void Adopt()
    {
        foreach (var archive in engine.Catalog.All.Where(archive => Home(archive.ChatId) is null))
        {
            var orphans = links.Where(link => engine.Catalog.Find(link.ChatId) is null).ToList();
            var known = orphans.FirstOrDefault(link => link.Category.Length > 0 && archive.Categories.ContainsKey(link.Category)) ?? orphans.FirstOrDefault(link => link.Category.Length == 0 && link.Name == archive.Title);
            if (known is not null) links = [.. links.Select(link => link.ChatId == known.ChatId ? link with { ChatId = archive.ChatId } : link)];
        }
    }

    /// <summary>Приводит папки и категории в соответствие. Правда, если с какой-то новой папкой решили подождать.</summary>
    private bool Tidy(string root)
    {
        var isUnsettled = false;
        foreach (var archive in engine.Catalog.All)
        {
            if (engine.TryPlace(archive.ChatId, out var info) && info is null) continue;
            try
            {
                isUnsettled |= Tidy(root, archive);
            }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException)
            {
                // Папку держит открытой Проводник или другая программа. В следующий раз получится.
                ErrorLog.Write("Папки", e);
                isUnsettled = true;
            }
        }
        return isUnsettled;
    }

    private bool Tidy(string root, Archive archive)
    {
        var home = Settle(root, Home(archive.ChatId) ?? new FolderLink
        {
            // Папка с таким именем могла быть и раньше. Чужие файлы без спроса не шифруем и не убираем.
            ChatId = archive.ChatId, Name = archive.Title,
            Folder = FolderNames.Free(FolderNames.ForFolder(archive.Title), busy => File.Exists(Path.Combine(root, busy)) || Directory.Exists(Path.Combine(root, busy)) && !Scanner.IsEmpty(Path.Combine(root, busy)) || links.Any(link => link.Category.Length == 0 && IsSame(link.Folder, busy))),
        });
        if (home.Name != archive.Title) Put(home with { Name = archive.Title });
        var place = Path.Combine(root, home.Folder);

        var live = archive.LiveCategories.ToDictionary(category => category.Id);
        foreach (var link in links.Where(link => link.ChatId == archive.ChatId && link.Category.Length > 0).ToList())
        {
            if (!live.TryGetValue(link.Category, out var category))
            {
                // Категорию убрали. Пустая папка больше не нужна, а то, что в ней осталось, уйдёт без категории.
                var old = Path.Combine(place, link.Folder);
                if (!Directory.Exists(old) || Scanner.IsEmpty(old) && Remove(old)) links = links.Remove(link);
                continue;
            }
            var settled = Settle(place, link);
            if (!IsSame(settled.Folder, link.Folder) && !FolderNames.IsUnnamed(settled.Folder) && !FolderNames.Same(settled.Folder, category.Name) && category.Name == link.Name)
            {
                // Папку переименовали в Проводнике: значит, так теперь называется и категория.
                var name = settled.Folder;
                renamed[category.Id] = time.GetUtcNow();
                engine.ChangeCategory(archive.ChatId, category.Id, card => card with { Name = name }).Watch("Имя категории");
                Put(settled with { Name = name });
            }
            else if (category.Name != link.Name && time.GetUtcNow() - renamed.GetValueOrDefault(category.Id) > Idle)
            {
                // Категорию переименовали здесь или на телефоне: переименовываем и папку.
                var target = FolderNames.ForFolder(category.Name);
                if (!IsSame(target, settled.Folder))
                {
                    target = FolderNames.Free(target, busy => Directory.Exists(Path.Combine(place, busy)));
                    Directory.Move(Path.Combine(place, settled.Folder), Path.Combine(place, target));
                }
                Put(settled with { Folder = target, Name = category.Name });
            }
        }

        var free = Scanner.Folders(place).Where(folder => !links.Any(link => link.ChatId == archive.ChatId && link.Category.Length > 0 && IsSame(link.Folder, folder.Name))).ToList();
        foreach (var category in live.Values.Where(category => Link(archive.ChatId, category.Id) is null))
        {
            var ready = free.FirstOrDefault(folder => FolderNames.Same(folder.Name, category.Name));
            if (ready is not null) free.Remove(ready);
            Settle(place, new FolderLink
            {
                ChatId = archive.ChatId, Category = category.Id, Name = category.Name,
                Folder = ready?.Name ?? FolderNames.Free(FolderNames.ForFolder(category.Name), busy => Directory.Exists(Path.Combine(place, busy)) || File.Exists(Path.Combine(place, busy))),
            });
        }

        // Новая папка — это новая категория. Но сначала ей дают имя.
        var isUnsettled = false;
        var now = time.GetUtcNow();
        foreach (var folder in free)
        {
            if (FolderNames.IsUnnamed(folder.Name)) continue;
            if (!firstSeen.TryGetValue(folder.FullName, out var since)) firstSeen[folder.FullName] = since = now;
            if (now - since < NamingTime)
            {
                isUnsettled = true;
                continue;
            }
            firstSeen.Remove(folder.FullName);
            var id = engine.AddCategory(archive.ChatId, folder.Name);
            Settle(place, new FolderLink { ChatId = archive.ChatId, Category = id, Folder = folder.Name, Name = folder.Name });
        }
        return isUnsettled;
    }

    /// <summary>Находит папку, даже если её переименовали, а пропавшую создаёт снова.</summary>
    private FolderLink Settle(string place, FolderLink link)
    {
        if (!Directory.Exists(Path.Combine(place, link.Folder)))
        {
            var renamed = link.FolderId is null || !Directory.Exists(place) ? null : Scanner.Folders(place).FirstOrDefault(folder => Native.FolderId(folder.FullName) == link.FolderId);
            if (renamed is not null) link = link with { Folder = renamed.Name };
            else Directory.CreateDirectory(Path.Combine(place, link.Folder));
        }
        var id = Native.FolderId(Path.Combine(place, link.Folder));
        if (id != link.FolderId) link = link with { FolderId = id };
        if (Link(link.ChatId, link.Category) != link) Put(link);
        return link;
    }

    private static bool Remove(string folder)
    {
        try
        {
            Directory.Delete(folder);
            return true;
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            return false;
        }
    }

    private bool IsQueued(string path) => engine.Outbox.Items.Any(shipment => shipment.Source is { } source && IsSame(source.Path, path));

    /// <summary>Отдаёт на шифрование всё, что положили в папки. Правда, если что-то ещё копируется.</summary>
    private bool Take(string root)
    {
        var isUnsettled = false;
        var now = time.GetUtcNow();
        var queued = engine.Outbox.Items.Select(shipment => shipment.Source?.Path).OfType<string>().ToHashSet(StringComparer.OrdinalIgnoreCase);
        var taken = engine.Importer.Paths();
        var here = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var jobs = new List<ImportJob>();
        foreach (var archive in engine.Catalog.All)
        {
            if (Home(archive.ChatId) is not { } home || engine.TryPlace(archive.ChatId, out var info) && info is null or { CanSend: false }) continue;
            var place = Path.Combine(root, home.Folder);
            if (!Directory.Exists(place)) continue;
            // Файлы прямо в папке группы остаются без категории.
            Look(place, "", deep: false);
            foreach (var link in links.Where(link => link.ChatId == archive.ChatId && link.Category.Length > 0))
                if (Path.Combine(place, link.Folder) is var folder && Directory.Exists(folder)) Look(folder, archive.LiveCategories.Any(category => category.Id == link.Category) ? link.Category : "", deep: true);

            void Look(string folder, string category, bool deep)
            {
                foreach (var file in Scanner.Files(folder, deep))
                {
                    here.Add(file.Path);
                    if (queued.Contains(file.Path) || leftovers.ContainsKey(file.Path) || taken.Contains(file.Path)) continue;
                    var isTroubled = troubles.TryGetValue(file.Path, out var trouble) && trouble.Size == file.Size && trouble.Changed == file.Changed;
                    if (isTroubled && now < trouble.Until) continue;
                    if (!seen.TryGetValue(file.Path, out var known) || known.Size != file.Size || known.Changed != file.Changed)
                    {
                        seen[file.Path] = (file.Size, file.Changed, now);
                        isUnsettled = true;
                        continue;
                    }
                    if (now - known.Since < QuietTime)
                    {
                        isUnsettled = true;
                        continue;
                    }
                    using var guard = FileGuard.TryOpen(file.Path);
                    if (guard is null || guard.Stamp.Size != file.Size || guard.Stamp.Changed != file.Changed)
                    {
                        // Файл ещё пишет другая программа.
                        isUnsettled = true;
                        continue;
                    }
                    // Вложенная папка в архиве не сохранится, поэтому её имя остаётся в комментарии.
                    var inner = Path.GetRelativePath(folder, Path.GetDirectoryName(file.Path)!);
                    jobs.Add(new ImportJob(archive.ChatId, file.Path, new Draft(Path.GetFileName(file.Path), category, inner == "." ? "" : inner.Replace('\\', '/'))) { Stamp = guard.Stamp, IsQuiet = isTroubled });
                }
            }
        }
        foreach (var gone in seen.Keys.Where(path => !here.Contains(path)).ToList()) seen.Remove(gone);
        foreach (var gone in troubles.Keys.Where(path => !here.Contains(path)).ToList()) troubles.TryRemove(gone, out _);
        if (jobs.Count > 0) engine.Importer.Add(jobs);
        return isUnsettled;
    }

    /// <summary>Убирает исходные файлы тех материалов, которые точно лежат в Telegram.</summary>
    private async Task Sweep(CancellationToken stop)
    {
        var now = time.GetUtcNow();
        foreach (var leftover in leftovers.Values.Where(leftover => leftover.NotBefore <= now).ToList())
        {
            stop.ThrowIfCancellationRequested();
            if (leftover.Item.Length == 0)
            {
                // Человек удалил материал, а вместе с ним и этот файл. На всякий случай он всегда уходит в Корзину.
                if (Eraser(leftover.File.Path, leftover.File.Stamp, true) == EraseResult.Refused) Later(leftover);
                else leftovers.TryRemove(leftover.File.Path, out _);
                continue;
            }
            if (engine.Account.State.Value is not SignIn.Ready || !engine.Account.Online.Value) continue;
            var messages = leftover.Messages.IsEmpty ? MessagesOf(leftover) : leftover.Messages;
            if (messages is null)
            {
                Later(leftover);
                continue;
            }
            bool isThere;
            try
            {
                isThere = !messages.Value.IsEmpty && await engine.Depot.Has(leftover.ChatId, messages.Value).ConfigureAwait(false);
            }
            catch (TdError e) when (!Refusal.IsConnection(e) && Refusal.Of(e).Reason != RefusalReason.Busy)
            {
                // Группы больше нет. Когда архив переедет в запасную, файл найдётся там или уйдёт заново.
                leftovers.TryRemove(leftover.File.Path, out _);
                continue;
            }
            // Пока файл ждал, материал могли удалить. Тогда единственная копия здесь, и трогать её нельзя.
            if (!isThere)
            {
                Leave(leftover);
                continue;
            }
            switch (Eraser(leftover.File.Path, leftover.File.Stamp, engine.Options.Current.Folders is not { Erase: true }))
            {
                case EraseResult.Refused:
                    // Файл открыт в другой программе.
                    Later(leftover);
                    break;
                case EraseResult.Different:
                    // На этом месте уже другой файл. Он пойдёт в архив как новый.
                    leftovers.TryRemove(leftover.File.Path, out _);
                    break;
                default:
                    leftovers.TryRemove(leftover.File.Path, out _);
                    RemoveEmpty(Path.GetDirectoryName(leftover.File.Path)!);
                    break;
            }
        }
    }

    private void Later(Leftover leftover) => leftovers.TryUpdate(leftover.File.Path, leftover with { NotBefore = time.GetUtcNow() + Idle }, leftover);

    /// <summary>Материала в Telegram нет, хотя он там был. Файл остаётся в папке, и сами его туда больше не шлём.</summary>
    private void Leave(Leftover leftover)
    {
        leftovers.TryRemove(leftover.File.Path, out _);
        troubles[leftover.File.Path] = (leftover.File.Stamp.Size, leftover.File.Stamp.Changed, DateTimeOffset.MaxValue);
    }

    /// <summary>Где лежит материал, повтор которого нашёлся в папке. Null, если он ещё сам уходит в Telegram или архив заперт.</summary>
    private ImmutableArray<long>? MessagesOf(Leftover leftover)
    {
        if (engine.Outbox.Items.Any(shipment => shipment.About == leftover.Item) || engine.Catalog.Find(leftover.ChatId) is not { } archive) return null;
        if (!archive.Items.TryGetValue(leftover.Item, out var held)) return [];
        var names = Enumerable.Range(0, held.Card.Parts).Select(part => DocName.Data(leftover.Item, part).ToString()).Append(held.File).ToList();
        return names.All(archive.Files.ContainsKey) ? [.. names.Select(name => archive.Files[name])] : null;
    }

    /// <summary>Убирает опустевшие вложенные папки. Папки групп и категорий остаются.</summary>
    private void RemoveEmpty(string folder)
    {
        if (engine.Options.Current.Folders is not { } settings) return;
        while (Path.GetRelativePath(settings.Root, folder).Split(Path.DirectorySeparatorChar) is { Length: > 2 } parts && parts[0] != ".." && !Directory.EnumerateFileSystemEntries(folder).Any() && Remove(folder)) folder = Path.GetDirectoryName(folder)!;
    }

    /// <summary>
    /// Материал удаляют из архива, а его исходный файл ещё лежит в папке. Если его оставить, он тут же вернулся бы в
    /// архив, поэтому файл уходит в Корзину.
    /// </summary>
    internal void Discard(SourceFile source)
    {
        leftovers[source.Path] = new Leftover(0, source, "", []);
        Wake();
    }
}
