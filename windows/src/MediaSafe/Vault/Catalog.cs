using System.Collections.Immutable;
using System.IO.Compression;
using System.Text.Json;
using System.Text.Json.Serialization;
using MediaSafe.Crypto;
using MediaSafe.Storage;

namespace MediaSafe.Vault;

/// <summary>Карточка и файл, из которого она прочитана.</summary>
public sealed record Held<T>(T Card, string File) where T : Card
{
    /// <summary>Действует правка с большим номером, потом более поздняя, а если и время совпало — с большим именем.</summary>
    public bool Beats(Held<T> other)
    {
        if (Card.Rev != other.Card.Rev) return Card.Rev > other.Card.Rev;
        if (Card.At != other.Card.At) return Card.At > other.Card.At;
        return string.CompareOrdinal(File, other.File) > 0;
    }
}

/// <summary>Закрытая группа или канал, где лежит архив, и всё, что о нём известно.</summary>
public sealed record Archive
{
    public required long ChatId { get; set; }
    public required string Title { get; set; }
    public bool IsChannel { get; set; }

    /// <summary>Логотип группы из Telegram, JPEG в base64. Пустой, если его нет.</summary>
    public string Face { get; set; } = "";

    /// <summary>По этой метке видно, что логотип сменили.</summary>
    public string FaceKey { get; set; } = "";

    /// <summary>Материалы по их номерам.</summary>
    public ImmutableDictionary<string, Held<ItemCard>> Items { get; set; } = ImmutableDictionary<string, Held<ItemCard>>.Empty;

    public ImmutableDictionary<string, Held<CategoryCard>> Categories { get; set; } = ImmutableDictionary<string, Held<CategoryCard>>.Empty;

    /// <summary>Файлы архива, которые есть в группе: имя и номер сообщения.</summary>
    public ImmutableDictionary<string, long> Files { get; set; } = ImmutableDictionary<string, long>.Empty;

    /// <summary>
    /// Прочитанные карточки, которые больше ни на что не влияют, и чьи они: прежние правки помнят номер
    /// материала или категории, а у записей незнакомого вида он пустой.
    /// </summary>
    public ImmutableDictionary<string, string> Old { get; set; } = ImmutableDictionary<string, string>.Empty;

    /// <summary>Запасная группа, если она есть.</summary>
    public Held<ReserveCard>? Reserve { get; set; }

    /// <summary>Что лежит в запасной группе: имя файла и номер сообщения.</summary>
    public ImmutableDictionary<string, long> Copies { get; set; } = ImmutableDictionary<string, long>.Empty;

    /// <summary>Самое новое из просмотренных сообщений.</summary>
    public long Newest { get; set; }

    /// <summary>Группа просмотрена до самого начала.</summary>
    public bool IsComplete { get; set; }

    [JsonIgnore]
    public IEnumerable<CategoryCard> LiveCategories => Categories.Values.Select(held => held.Card).Where(card => !card.Gone).OrderBy(card => card.Order).ThenBy(card => card.Name, StringComparer.CurrentCultureIgnoreCase);

    /// <summary>
    /// Номер запасной группы, ноль — страховки нет. Сама запасная группа тоже хранит карточку о себе, и если
    /// открыть её как обычную, запасной для самой себя она не считается.
    /// </summary>
    [JsonIgnore] public long ReserveId => Reserve is { Card: { Gone: false, Chat: var chat } } && chat != ChatId ? chat : 0;

    /// <summary>Номер категории материала. Пустой, если её удалили или карточка категории ещё не пришла.</summary>
    public string CategoryOf(ItemCard item) => Categories.TryGetValue(item.Category, out var held) && !held.Card.Gone ? item.Category : "";

    /// <summary>Все части оригинала на месте, его можно открыть.</summary>
    public bool HasOriginal(ItemCard item) => Enumerable.Range(0, item.Parts).All(part => Files.ContainsKey(DocName.Data(item.Id, part).ToString()));

    /// <summary>
    /// Первая версия программы не записывала день добавления, а после правки его уже не узнать. Зато он известен
    /// самому Telegram: в этот день пришла первая часть оригинала.
    /// </summary>
    public Archive Dated(IReadOnlyDictionary<string, DateTimeOffset> arrived)
    {
        var fixes = Items.Where(item => item.Value.Card is { Added: null, Rev: > 1 } && arrived.ContainsKey(item.Key))
            .Select(item => KeyValuePair.Create(item.Key, item.Value with { Card = item.Value.Card with { Added = arrived[item.Key] } })).ToList();
        return fixes.Count == 0 ? this : this with { Items = Items.SetItems(fixes) };
    }

    /// <summary>Учитывает карточку, если она новее известной.</summary>
    public Archive With(Card card, string file) => card switch
    {
        ItemCard item => Settle(Items.GetValueOrDefault(item.Id), new Held<ItemCard>(item, file), (archive, held) => archive with { Items = archive.Items.SetItem(item.Id, held) }),
        CategoryCard category => Settle(Categories.GetValueOrDefault(category.Id), new Held<CategoryCard>(category, file), (archive, held) => archive with { Categories = archive.Categories.SetItem(category.Id, held) }),
        ReserveCard reserve => Settle(Reserve, new Held<ReserveCard>(reserve, file), (archive, held) => archive.Insured(held)),
        _ => this,
    };

    /// <summary>Запасная группа могла смениться. Что лежит в новой, ещё неизвестно, а номера сообщений из прежней к ней не подходят.</summary>
    private Archive Insured(Held<ReserveCard> held)
    {
        var next = this with { Reserve = held };
        return next.ReserveId == ReserveId ? next : next with { Copies = Copies.Clear() };
    }

    private Archive Settle<T>(Held<T>? known, Held<T> fresh, Func<Archive, Held<T>, Archive> put) where T : Card
    {
        if (known?.File == fresh.File) return this;
        if (known is not null && !fresh.Beats(known)) return this with { Old = Old.SetItem(fresh.File, fresh.Card.Id) };
        return put(known is null ? this : this with { Old = Old.SetItem(known.File, known.Card.Id) }, fresh);
    }
}

[JsonSourceGenerationOptions(PropertyNamingPolicy = JsonKnownNamingPolicy.CamelCase)]
[JsonSerializable(typeof(ImmutableArray<Archive>))]
internal sealed partial class CatalogJson : JsonSerializerContext;

/// <summary>
/// Каталог всех архивов. В памяти он есть, только пока архив открыт, а на диске всегда зашифрован.
/// Потерять его не страшно: он восстанавливается по карточкам из Telegram.
/// </summary>
public sealed class Catalog(string path)
{
    private static readonly byte[] Bound = "mediasafe/v1/catalog"u8.ToArray();

    private readonly Lock gate = new();

    /// <summary>
    /// Пишет на диск, открывает и закрывает каталог всегда кто-то один. Иначе два сохранения подрались бы за
    /// временный файл, а блокировка стёрла бы ключ из-под рук у того, кто им шифрует.
    /// </summary>
    private readonly Lock saving = new();

    private ImmutableDictionary<long, Archive> archives = ImmutableDictionary<long, Archive>.Empty;
    private ImmutableArray<long> order = [];
    private byte[]? key;
    private int version;
    private int saved;
    private int session;

    /// <summary>Архив заперли, и каталог забыт.</summary>
    public event Action? Closed;

    /// <summary>Растёт с каждым изменением.</summary>
    public int Version => Volatile.Read(ref version);

    /// <summary>Который раз каталог открыт. Долгая работа узнаёт по этому номеру, что её начало уже забыто.</summary>
    public int Session => Volatile.Read(ref session);

    public bool IsOpen
    {
        get
        {
            lock (gate) return key is not null;
        }
    }

    /// <summary>Архивы в том порядке, в котором их выбрал пользователь.</summary>
    public ImmutableArray<Archive> All
    {
        get
        {
            lock (gate) return [.. order.Select(chat => archives[chat])];
        }
    }

    public Archive? Find(long chatId)
    {
        lock (gate) return archives.GetValueOrDefault(chatId);
    }

    /// <summary>Открывает каталог ключом архива. Испорченный каталог начинается заново.</summary>
    public void Open(ArchiveKey archive)
    {
        lock (saving)
        {
            var opening = archive.For(KeyPurpose.Catalog);
            var content = Read(opening);
            lock (gate)
            {
                key = opening;
                Take(content);
                session++;
                version++;
                saved = version;
            }
        }
    }

    /// <summary>Забывает всё, что держал в памяти. Помешать этому не может ничто, даже полный диск.</summary>
    public void Close()
    {
        lock (saving)
        {
            try
            {
                Save();
            }
            catch (Exception e)
            {
                // Каталог восстановится по карточкам, а оставить его открытым нельзя.
                ErrorLog.Write("Каталог", e);
            }
            lock (gate)
            {
                if (key is not null) System.Security.Cryptography.CryptographicOperations.ZeroMemory(key);
                key = null;
                Take([]);
                version++;
                saved = version;
            }
        }
        Closed?.Invoke();
    }

    public void Add(Archive archive)
    {
        lock (gate)
        {
            if (archives.ContainsKey(archive.ChatId)) return;
            archives = archives.Add(archive.ChatId, archive);
            order = order.Add(archive.ChatId);
            version++;
        }
    }

    /// <summary>Убирает архив из программы. Сообщения в Telegram остаются.</summary>
    public void Remove(long chatId)
    {
        lock (gate)
        {
            if (!archives.ContainsKey(chatId)) return;
            archives = archives.Remove(chatId);
            order = order.Remove(chatId);
            version++;
        }
    }

    /// <summary>Архив переехал в другую группу. Место в списке у него прежнее.</summary>
    public void Move(long chatId, Archive next)
    {
        lock (gate)
        {
            if (!archives.ContainsKey(chatId)) return;
            archives = archives.Remove(chatId).SetItem(next.ChatId, next);
            order = [.. order.Where(known => known != next.ChatId).Select(known => known == chatId ? next.ChatId : known)];
            version++;
        }
    }

    /// <param name="chatId">Группа.</param>
    /// <param name="change">Что поменять.</param>
    /// <param name="during">Номер открытия, для которого правка имеет смысл. Если каталог с тех пор закрывали, правка пропускается.</param>
    public void Change(long chatId, Func<Archive, Archive> change, int? during = null)
    {
        lock (gate)
        {
            if (during is { } expected && expected != session || !archives.TryGetValue(chatId, out var archive)) return;
            var next = change(archive);
            if (ReferenceEquals(next, archive)) return;
            archives = archives.SetItem(chatId, next);
            version++;
        }
    }

    /// <summary>Записывает каталог на диск, если он изменился.</summary>
    public void Save()
    {
        lock (saving)
        {
            byte[] sealing;
            ImmutableArray<Archive> content;
            int now;
            lock (gate)
            {
                if (key is null || saved == version) return;
                (sealing, content, now) = (key, [.. order.Select(chat => archives[chat])], version);
            }
            using var packed = new MemoryStream();
            using (var zip = new GZipStream(packed, CompressionLevel.Fastest, leaveOpen: true)) JsonSerializer.Serialize(zip, content, CatalogJson.Default.ImmutableArrayArchive);
            SafeFile.Write(path, Sealer.Seal(packed.GetBuffer().AsSpan(0, (int)packed.Length), sealing, Bound));
            lock (gate) saved = Math.Max(saved, now);
        }
    }

    private void Take(ImmutableArray<Archive> content)
    {
        archives = content.ToImmutableDictionary(archive => archive.ChatId);
        order = [.. content.Select(archive => archive.ChatId)];
    }

    private ImmutableArray<Archive> Read(byte[] key)
    {
        if (!File.Exists(path)) return [];
        try
        {
            using var unzip = new GZipStream(new MemoryStream(Opener.Open(File.ReadAllBytes(path), key, Bound)), CompressionMode.Decompress);
            return JsonSerializer.Deserialize(unzip, CatalogJson.Default.ImmutableArrayArchive);
        }
        catch (Exception e) when (e is SealBrokenException or InvalidDataException or JsonException)
        {
            ErrorLog.Write("Каталог", e);
            return [];
        }
    }
}
