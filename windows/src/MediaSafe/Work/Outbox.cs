using System.Collections.Immutable;
using System.Text.Json;
using System.Text.Json.Serialization;
using MediaSafe.Files;
using MediaSafe.Storage;
using MediaSafe.Vault;

namespace MediaSafe.Work;

/// <summary>Один файл отправки.</summary>
public sealed record ShipmentFile
{
    public required string Name { get; set; }
    public required long Size { get; set; }

    /// <summary>Его уже пробовали отправить. Прежде чем повторить, надо посмотреть, не дошёл ли он.</summary>
    public bool Tried { get; set; }

    /// <summary>Номер сообщения в группе. Ноль, пока Telegram не подтвердил.</summary>
    public long MessageId { get; set; }
}

/// <summary>Исходный файл из папки категории. Когда всё окажется в Telegram, программа уберёт его.</summary>
public sealed record SourceFile(string Path, FileStamp Stamp);

/// <summary>Отправка: части оригинала и карточка или одна карточка, если её просто исправили.</summary>
public sealed record Shipment
{
    public required string Id { get; set; }
    public required long ChatId { get; set; }

    /// <summary>Номер материала или категории, к которым это относится. Сама карточка зашифрована, и иначе этого не узнать.</summary>
    public string About { get; set; } = "";

    /// <summary>По часам Telegram.</summary>
    public required DateTimeOffset Created { get; set; }

    public required ImmutableArray<ShipmentFile> Files { get; set; }

    /// <summary>Null, если исходный файл трогать нельзя: его выбрали или перетащили в окно.</summary>
    public SourceFile? Source { get; set; }

    [JsonIgnore] public long Size => Files.Sum(file => file.Size);
    [JsonIgnore] public long Sent => Files.Where(file => file.MessageId != 0).Sum(file => file.Size);
}

[JsonSerializable(typeof(Shipment))]
internal sealed partial class OutboxJson : JsonSerializerContext;

/// <summary>
/// Очередь отправки на диске. В ней лежит только шифротекст, поэтому загрузка идёт и при запертом архиве,
/// а после перезапуска продолжается сама.
/// </summary>
public sealed class Outbox
{
    private const string Job = "job.bin", Unfinished = ".new";

    private readonly string folder;
    private readonly ICipher cipher;
    private readonly Lock gate = new();
    private ImmutableArray<Shipment> items = [];
    private int version;

    public Outbox(string folder, ICipher cipher)
    {
        (this.folder, this.cipher) = (folder, cipher);
        if (!Directory.Exists(folder)) return;
        foreach (var place in Directory.EnumerateDirectories(folder).ToList())
        {
            if (Read(place) is { } shipment) items = items.Add(shipment);
            // Упаковка оборвалась на полпути. Исходный файл цел, упакуют его заново.
            else if (place.EndsWith(Unfinished, StringComparison.Ordinal)) Erase(place);
        }
        items = [.. items.OrderBy(item => item.Created)];
    }

    public int Version => Volatile.Read(ref version);

    /// <summary>Отправку убрали: она закончена или больше не нужна.</summary>
    public event Action<string>? Removed;

    /// <summary>Отправки от старых к новым.</summary>
    public ImmutableArray<Shipment> Items
    {
        get
        {
            lock (gate) return items;
        }
    }

    /// <summary>Папка для новой отправки. Пока её не приняли, для очереди её нет.</summary>
    public string Draft(string id) => Directory.CreateDirectory(Path.Combine(folder, id + Unfinished)).FullName;

    /// <summary>Принимает собранную отправку. Оборваться посередине это не может.</summary>
    /// <returns>Группа, в которую она пойдёт: пока файл шифровался, архив мог переехать.</returns>
    public long Accept(Shipment shipment)
    {
        var draft = Path.Combine(folder, shipment.Id + Unfinished);
        Write(draft, shipment);
        Directory.Move(draft, Path.Combine(folder, shipment.Id));
        lock (gate)
        {
            if (moves.TryGetValue(shipment.ChatId, out var home))
            {
                shipment = shipment with { ChatId = home };
                Write(Path.Combine(folder, shipment.Id), shipment);
            }
            items = items.Add(shipment);
            version++;
        }
        return shipment.ChatId;
    }

    /// <summary>Отказаться от несобранной отправки.</summary>
    public void Abandon(string id) => Erase(Path.Combine(folder, id + Unfinished));

    /// <summary>Ложь, если этой отправки в очереди уже нет: материал удалили, или весь архив переехал в другую группу.</summary>
    public bool Update(Shipment shipment) => Update(shipment, shipment.ChatId);

    private bool Update(Shipment shipment, long from)
    {
        lock (gate)
        {
            var index = items.IndexOf(items.FirstOrDefault(item => item.Id == shipment.Id && item.ChatId == from)!);
            if (index < 0) return false;
            Write(Path.Combine(folder, shipment.Id), shipment);
            items = items.SetItem(index, shipment);
            version++;
            return true;
        }
    }

    /// <summary>Убирает отправку и возвращает её последнее состояние. Null, если её уже нет.</summary>
    public Shipment? Remove(string id)
    {
        Shipment? removed;
        lock (gate)
        {
            removed = items.FirstOrDefault(item => item.Id == id);
            items = items.RemoveAll(item => item.Id == id);
            version++;
        }
        Removed?.Invoke(id);
        Erase(Path.Combine(folder, id));
        return removed;
    }

    /// <summary>Куда переехали архивы, пока программа работает. Файл мог начать шифроваться ещё для прежней группы.</summary>
    private readonly Dictionary<long, long> moves = [];

    /// <summary>Архив переехал в другую группу: всё, что ещё не ушло, пойдёт в неё с самого начала.</summary>
    public void Move(long from, long to)
    {
        ImmutableArray<Shipment> left;
        lock (gate)
        {
            moves[from] = to;
            left = items;
        }
        foreach (var shipment in left.Where(shipment => shipment.ChatId == from))
            Update(shipment with { ChatId = to, Files = [.. shipment.Files.Select(file => file with { Tried = false, MessageId = 0 })] }, from);
    }

    public string PathOf(Shipment shipment, ShipmentFile file) => Path.Combine(folder, shipment.Id, file.Name);

    /// <summary>Где лежит ещё не отправленный файл. Null, если его в очереди нет.</summary>
    public string? Find(DocName name)
    {
        var wanted = name.ToString();
        foreach (var shipment in Items)
            if (shipment.Files.Any(file => file.Name == wanted) && PathOf(shipment, shipment.Files.First(file => file.Name == wanted)) is var path && File.Exists(path)) return path;
        return null;
    }

    private void Write(string place, Shipment shipment) =>
        SafeFile.Write(Path.Combine(place, Job), cipher.Protect(JsonSerializer.SerializeToUtf8Bytes(shipment, OutboxJson.Default.Shipment)));

    private Shipment? Read(string place)
    {
        if (place.EndsWith(Unfinished, StringComparison.Ordinal)) return null;
        try
        {
            return cipher.Unprotect(File.ReadAllBytes(Path.Combine(place, Job))) is { } text ? JsonSerializer.Deserialize(text, OutboxJson.Default.Shipment) : null;
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or JsonException)
        {
            ErrorLog.Write("Очередь", e);
            return null;
        }
    }

    private static void Erase(string place)
    {
        try
        {
            if (Directory.Exists(place)) Directory.Delete(place, recursive: true);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            // Там только шифротекст. Уберётся при следующем запуске.
        }
    }
}
