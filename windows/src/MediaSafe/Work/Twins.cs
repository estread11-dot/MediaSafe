using System.Collections.Concurrent;
using System.Collections.Immutable;
using MediaSafe.Telegram;
using MediaSafe.Vault;

namespace MediaSafe.Work;

/// <summary>Точно такой же материал, который в архиве уже есть.</summary>
/// <param name="Id">Его номер.</param>
/// <param name="IsSure">Проверено, что он и правда лежит в Telegram или стоит в очереди. Без связи этого не узнать.</param>
public sealed record Twin(string Id, bool IsSure);

/// <summary>
/// По чему узнаются повторы, пока архив заперт: отпечатки, случайные номера и имена файлов. Названий и
/// комментариев здесь нет.
/// </summary>
public sealed class Prints
{
    private readonly Lock gate = new();
    private readonly Dictionary<(long Chat, string Print), ImmutableArray<(string Id, int Parts)>> known = [];
    private readonly Dictionary<long, ImmutableDictionary<string, long>> files = [];

    internal Prints(IEnumerable<Archive> archives)
    {
        foreach (var archive in archives)
        {
            files[archive.ChatId] = archive.Files;
            foreach (var held in archive.Items.Values) Add(archive.ChatId, held.Card);
        }
    }

    internal void Add(long chatId, ItemCard item)
    {
        lock (gate) known[(chatId, item.Print)] = [.. known.GetValueOrDefault((chatId, item.Print), []), (item.Id, item.Parts)];
    }

    internal ImmutableArray<(string Id, int Parts)> Of(long chatId, string print)
    {
        lock (gate) return known.GetValueOrDefault((chatId, print), []);
    }

    internal long MessageOf(long chatId, string file)
    {
        lock (gate) return files.GetValueOrDefault(chatId)?.GetValueOrDefault(file) ?? 0;
    }
}

/// <summary>
/// Ищет повторы. Каталог может отставать от группы: материал удалили на другом устройстве, а здесь об этом
/// ещё не знают. Сказать «такой уже есть» можно, только посмотрев в саму группу: после этих слов человек
/// сотрёт исходный файл.
/// </summary>
public sealed class Twins(Catalog catalog, Outbox outbox, Account account, IDepot depot, TimeProvider time)
{
    private static readonly TimeSpan Patience = TimeSpan.FromSeconds(30);

    /// <summary>Что отправила сама программа с тех пор, как её запустили. Запертый каталог этого не видит.</summary>
    private readonly ConcurrentDictionary<string, long> posted = new();

    public void Note(long chatId, StoredFile file) => posted[file.Name.ToString()] = file.MessageId;

    /// <summary>Запоминает всё нужное для поиска. Во время работы архив могут запереть.</summary>
    public Prints Remember() => new(catalog.All);

    public async Task<Twin?> Find(long chatId, string print, Prints prints, CancellationToken stop)
    {
        var fresh = catalog.Find(chatId)?.Items.Values.Where(held => held.Card.Print == print).Select(held => (held.Card.Id, held.Card.Parts)) ?? [];
        Twin? unsure = null;
        foreach (var (id, parts) in fresh.Concat(prints.Of(chatId, print)).Distinct().ToList())
            switch (await IsWhole(chatId, id, parts, prints, stop).ConfigureAwait(false))
            {
                case true: return new Twin(id, IsSure: true);
                case null: unsure ??= new Twin(id, IsSure: false); break;
            }
        return unsure;
    }

    /// <summary>Все ли части материала на месте. Null, если сейчас этого не узнать.</summary>
    private async Task<bool?> IsWhole(long chatId, string id, int parts, Prints prints, CancellationToken stop)
    {
        var archive = catalog.Find(chatId);
        var queued = outbox.Items.Where(shipment => shipment.ChatId == chatId).SelectMany(shipment => shipment.Files).Select(file => file.Name).ToHashSet();
        var messages = new List<long>();
        for (var part = 0; part < parts; part++)
        {
            var name = DocName.Data(id, part).ToString();
            if (queued.Contains(name)) continue;
            var message = archive?.Files.GetValueOrDefault(name) ?? prints.MessageOf(chatId, name);
            if (message == 0) message = posted.GetValueOrDefault(name);
            // В запертом архиве не видно, что ушло в группу за последние минуты.
            if (message == 0) return archive is { IsComplete: true } ? false : null;
            messages.Add(message);
        }
        if (messages.Count == 0) return true;
        if (account.State.Value is not SignIn.Ready || !account.Online.Value) return null;
        try
        {
            return await depot.Has(chatId, messages).WaitAsync(Patience, time, stop).ConfigureAwait(false);
        }
        catch (Exception e) when (e is TdError or TimeoutException)
        {
            return null;
        }
    }
}
