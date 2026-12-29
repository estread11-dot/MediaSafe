using System.Collections.Immutable;
using System.Security.Cryptography;
using System.Text;
using MediaSafe.Crypto;
using MediaSafe.Files;
using MediaSafe.Media;
using MediaSafe.Storage;
using MediaSafe.Vault;

namespace MediaSafe.Work;

/// <summary>Что пользователь указал перед отправкой.</summary>
public sealed record Draft(string Name, string Category = "", string Comment = "", DateTimeOffset? Created = null);

public abstract record PackResult
{
    public sealed record Packed(ItemCard Item) : PackResult;

    /// <summary>Точно такой же материал в этом архиве уже есть.</summary>
    public sealed record Duplicate(Twin Twin) : PackResult;
}

/// <summary>Файл в папке изменился или его подменили, пока до него доходила очередь.</summary>
public sealed class FileChangedException() : IOException("Файл изменился");

/// <summary>На диске нет места под шифротекст.</summary>
public sealed class NoRoomException() : IOException("На диске не хватает места, чтобы зашифровать этот файл");

/// <summary>
/// Шифрует файлы и правки и ставит их в очередь. Исходный файл только читается. На диск программа пишет
/// уже шифротекст, открытых копий и временных файлов не бывает.
/// </summary>
public sealed class Packer(KeyStore keys, Outbox outbox, Catalog catalog, Cache cache, Twins twins, IMediaProbe probe, Func<DateTimeOffset> serverNow, long partSize = SealedFormat.PartSize)
{
    private const int Portion = 1 << 20;

    /// <summary>Столько остаётся свободным, чтобы самой программе и Windows было куда записывать.</summary>
    private const long Spare = 64 << 20;

    /// <summary>Сколько места на диске, где лежит эта папка. Подменяется только в тестах.</summary>
    internal Func<string, long> FreeSpace { get; set; } = place => new DriveInfo(Path.GetPathRoot(Path.GetFullPath(place))!).AvailableFreeSpace;

    /// <param name="key">Ключ архива. Он остаётся у того, кто его дал.</param>
    /// <param name="chatId">Группа.</param>
    /// <param name="path">Исходный файл.</param>
    /// <param name="draft">Название, категория, комментарий и дата.</param>
    /// <param name="prints">По чему узнавать повторы: архив могут запереть, пока файл шифруется.</param>
    /// <param name="progress">Сколько байт уже зашифровано.</param>
    /// <param name="stop">Прервать и убрать за собой.</param>
    /// <param name="expected">Приметы файла из папки категории. Потом его уберут, поэтому и проверка строже. Null для остальных.</param>
    public async Task<PackResult> Pack(ArchiveKey key, long chatId, string path, Draft draft, Prints prints, Action<long> progress, CancellationToken stop, FileStamp? expected = null)
    {
        var facts = await probe.Look(path, stop).ConfigureAwait(false);
        await using var source = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read, 1 << 16, FileOptions.SequentialScan | FileOptions.Asynchronous);
        if (expected is not null && Native.Stamp(source.SafeFileHandle) != expected) throw new FileChangedException();
        var size = source.Length;
        var (id, card) = (DocName.NewId(), DocName.Card(DocName.NewId()));
        var parts = (int)Math.Max(1, (size + partSize - 1) / partSize);
        var place = outbox.Draft(card.Id);
        try
        {
            Room(place, size);
            var files = ImmutableArray.CreateBuilder<ShipmentFile>(parts + 1);
            var content = key.For(KeyPurpose.Content);
            var print = IncrementalHash.CreateHMAC(HashAlgorithmName.SHA256, key.For(KeyPurpose.Fingerprint));
            var buffer = GC.AllocateUninitializedArray<byte>(Portion, pinned: true);
            try
            {
                long done = 0;
                for (var part = 0; part < parts; part++)
                {
                    var name = DocName.Data(id, part);
                    var file = Path.Combine(place, name.ToString());
                    await using (var output = new FileStream(file, FileMode.CreateNew, FileAccess.Write, FileShare.None, Portion))
                    {
                        using var sealer = new Sealer(output, content, name.Bound(parts));
                        var end = Math.Min(size, (part + 1) * partSize);
                        while (done < end)
                        {
                            var read = await source.ReadAsync(buffer.AsMemory(0, (int)Math.Min(buffer.Length, end - done)), stop).ConfigureAwait(false);
                            if (read == 0) throw new IOException("Файл изменился, пока его читали");
                            print.AppendData(buffer, 0, read);
                            sealer.Write(buffer.AsSpan(0, read));
                            progress(done += read);
                        }
                        sealer.Finish();
                        output.Flush(flushToDisk: true);
                    }
                    files.Add(new ShipmentFile { Name = name.ToString(), Size = new FileInfo(file).Length });
                }
                var mark = Convert.ToHexStringLower(print.GetHashAndReset());
                if (await twins.Find(chatId, mark, prints, stop).ConfigureAwait(false) is { } twin)
                {
                    outbox.Abandon(card.Id);
                    return new PackResult.Duplicate(twin);
                }

                if (expected is not null) Prove(place, files, id, size, content, key, mark);

                var now = serverNow();
                var item = new ItemCard
                {
                    Id = id, At = now, Added = now, Name = draft.Name, Type = facts.Type, Mime = facts.Mime, Size = size, Parts = parts, Part = partSize,
                    Created = draft.Created ?? facts.Taken ?? Oldest(path), Category = draft.Category, Comment = draft.Comment,
                    Width = facts.Width, Height = facts.Height, Seconds = facts.Seconds, Print = mark, Thumb = facts.Thumb.Length,
                };
                stop.ThrowIfCancellationRequested();
                files.Add(Seal(place, card, item, facts.Thumb, key));
                var home = outbox.Accept(new Shipment { Id = card.Id, ChatId = chatId, About = id, Created = now, Files = files.ToImmutable(), Source = expected is { } stamp ? new SourceFile(path, stamp) : null });
                prints.Add(chatId, item);
                catalog.Change(home, archive => archive.With(item, card.ToString()));
                return new PackResult.Packed(item);
            }
            finally
            {
                CryptographicOperations.ZeroMemory(content);
                CryptographicOperations.ZeroMemory(buffer);
                print.Dispose();
            }
        }
        catch
        {
            outbox.Abandon(card.Id);
            throw;
        }
    }

    /// <summary>
    /// Текстовое сообщение. В архиве это такой же материал, как и файл: внутри лежит сам текст, он же стоит в комментарии.
    /// Поэтому формат прежний, а программы, которые о сообщениях не знают, показывают файл с этим текстом.
    /// </summary>
    public ItemCard Write(long chatId, string category, string text)
    {
        using var key = keys.Lease() ?? throw new InvalidOperationException("Архив заперт");
        var (id, card) = (DocName.NewId(), DocName.Card(DocName.NewId()));
        var data = Encoding.UTF8.GetBytes(text);
        var content = key.For(KeyPurpose.Content);
        var place = outbox.Draft(card.Id);
        try
        {
            Room(place, data.Length);
            var name = DocName.Data(id, 0);
            using var sealed_ = new MemoryStream();
            using (var sealer = new Sealer(sealed_, content, name.Bound(1)))
            {
                sealer.Write(data);
                sealer.Finish();
            }
            SafeFile.Write(Path.Combine(place, name.ToString()), sealed_.ToArray());
            var now = serverNow();
            var item = new ItemCard
            {
                Id = id, At = now, Added = now, Created = now, Name = ItemCard.NoteName, Type = ItemType.File, Mime = ItemCard.NoteMime, Size = data.Length, Part = partSize, Category = category, Comment = text,
                Print = Convert.ToHexStringLower(HMACSHA256.HashData(key.For(KeyPurpose.Fingerprint), data)),
            };
            ImmutableArray<ShipmentFile> files = [new ShipmentFile { Name = name.ToString(), Size = sealed_.Length }, Seal(place, card, item, [], key)];
            var home = outbox.Accept(new Shipment { Id = card.Id, ChatId = chatId, About = id, Created = now, Files = files });
            catalog.Change(home, archive => archive.With(item, card.ToString()));
            return item;
        }
        catch
        {
            outbox.Abandon(card.Id);
            throw;
        }
        finally
        {
            CryptographicOperations.ZeroMemory(content);
            CryptographicOperations.ZeroMemory(data);
        }
    }

    /// <summary>
    /// Исходный файл потом исчезнет. Поэтому ещё до отправки расшифровываем то, что лежит в очереди, и сверяем с ним:
    /// ошибка диска или памяти не должна стоить единственной копии.
    /// </summary>
    private static void Prove(string place, IReadOnlyList<ShipmentFile> files, string id, long size, byte[] content, ArchiveKey key, string mark)
    {
        using var reader = new SealedReader([.. files.Select(file => new SealedFile(Path.Combine(place, file.Name)))], content, part => DocName.Data(id, part).Bound(files.Count));
        using var print = IncrementalHash.CreateHMAC(HashAlgorithmName.SHA256, key.For(KeyPurpose.Fingerprint));
        var buffer = GC.AllocateUninitializedArray<byte>(Portion, pinned: true);
        try
        {
            while (reader.Read(buffer) is > 0 and var read) print.AppendData(buffer, 0, read);
        }
        finally
        {
            CryptographicOperations.ZeroMemory(buffer);
        }
        if (reader.Length != size || Convert.ToHexStringLower(print.GetHashAndReset()) != mark) throw new SealBrokenException();
    }

    /// <summary>Зашифрованный файл на этом диске.</summary>
    private sealed class SealedFile(string path) : ISegmentSource, IDisposable
    {
        private readonly FileStream file = new(path, FileMode.Open, FileAccess.Read, FileShare.Read);

        public long Length => file.Length;

        public ReadOnlyMemory<byte> Read(int segment, CancellationToken stop)
        {
            file.Position = (long)segment * SealedFormat.Segment;
            var data = new byte[Math.Min(SealedFormat.Segment, file.Length - file.Position)];
            file.ReadExactly(data);
            return data;
        }

        public bool Discard(int segment) => false;
        public void Dispose() => file.Dispose();
    }

    /// <summary>Отправляет исправленную карточку: новое название, категорию или комментарий.</summary>
    /// <param name="chatId">Группа.</param>
    /// <param name="card">Карточка с новыми полями. Номер правки программа увеличит сама.</param>
    /// <param name="thumb">Миниатюра или картинка категории: у исправленной карточки она прежняя.</param>
    public void Send(long chatId, Card card, byte[] thumb)
    {
        using var key = keys.Lease() ?? throw new InvalidOperationException("Архив заперт");
        var name = DocName.Card(DocName.NewId());
        var now = serverNow();
        var place = outbox.Draft(name.Id);
        var known = catalog.Find(chatId);
        var rev = card switch
        {
            ItemCard => known?.Items.GetValueOrDefault(card.Id)?.Card.Rev ?? 0,
            CategoryCard => known?.Categories.GetValueOrDefault(card.Id)?.Card.Rev ?? 0,
            ReserveCard => known?.Reserve?.Card.Rev ?? 0,
            _ => 0,
        };
        // День добавления от правки меняться не должен, даже если прежняя карточка его не хранила.
        if (card is ItemCard item) card = item with { Added = item.AddedAt, Thumb = thumb.Length };
        if (card is CategoryCard category) card = category with { Thumb = thumb.Length };
        // Каталог мог забыть карточку, а в группе лежит её прежняя правка: новая всё равно должна быть старше.
        card = card with { Rev = Math.Max(rev + 1, card.Rev), At = now };
        var file = Seal(place, name, card, thumb, key);
        var home = outbox.Accept(new Shipment { Id = name.Id, ChatId = chatId, About = card.Id, Created = now, Files = [file] });
        catalog.Change(home, archive => archive.With(card, name.ToString()));
    }

    /// <summary>Карточка сразу попадает и в кеш: по ней окно покажет миниатюру, не дожидаясь отправки.</summary>
    private ShipmentFile Seal(string place, DocName name, Card card, byte[] thumb, ArchiveKey key)
    {
        var data = CardFile.Pack(card, thumb, name, key.For(KeyPurpose.Card));
        SafeFile.Write(Path.Combine(place, name.ToString()), data);
        cache.Write(name, data);
        return new ShipmentFile { Name = name.ToString(), Size = data.Length };
    }

    private static DateTimeOffset Oldest(string path)
    {
        var file = new FileInfo(path);
        // У скопированного файла время создания новее, чем время изменения.
        return file.LastWriteTimeUtc < file.CreationTimeUtc ? file.LastWriteTimeUtc : file.CreationTimeUtc;
    }

    private void Room(string place, long size)
    {
        var lacking = size + Spare - FreeSpace(place);
        if (lacking <= 0) return;
        // Копии из Telegram можно скачать заново, а новый материал ждать не должен.
        cache.Shrink(lacking);
        if (FreeSpace(place) < size + Spare) throw new NoRoomException();
    }
}
