using System.Collections.Concurrent;
using MediaSafe.Crypto;
using MediaSafe.Storage;
using MediaSafe.Telegram;
using MediaSafe.Vault;

namespace MediaSafe.Work;

/// <summary>
/// Открывает оригиналы для просмотрщика и плеера. Нужные куски берутся из очереди отправки, потом из кеша,
/// потом из Telegram, а расшифровываются только в памяти.
/// </summary>
public sealed class Originals(KeyStore keys, Catalog catalog, Outbox outbox, Cache cache, IDepot depot)
{
    /// <summary>Поток с перемоткой. Закрыть его обязан тот, кто открыл: вместе с ним из памяти исчезнет всё открытое.</summary>
    /// <param name="chatId">Группа.</param>
    /// <param name="item">Материал.</param>
    /// <param name="isPassing">Читают один раз подряд, и в кеше этому делать нечего.</param>
    public SealedReader Open(long chatId, ItemCard item, bool isPassing = false)
    {
        var key = keys.Key ?? throw new InvalidOperationException("Архив заперт");
        var sources = Enumerable.Range(0, item.Parts).Select(part =>
        {
            return (ISegmentSource)new Part(DocName.Data(item.Id, part), SealedSize(item, part), name => catalog.Find(chatId)?.Files.GetValueOrDefault(name.ToString()) ?? 0, chatId, outbox, cache, depot, isPassing);
        }).ToList();
        var content = key.For(KeyPurpose.Content);
        try
        {
            return new SealedReader(sources, content, part => DocName.Data(item.Id, part).Bound(item.Parts));
        }
        finally
        {
            System.Security.Cryptography.CryptographicOperations.ZeroMemory(content);
        }
    }

    /// <summary>
    /// Заранее скачивает оригинал в кеш, зашифрованным. Сначала начало и самый конец: с них плеер и начинает, поэтому видео
    /// заиграет сразу, даже если остальное ещё не готово.
    /// </summary>
    /// <param name="chatId">Группа.</param>
    /// <param name="item">Материал.</param>
    /// <param name="most">Больше стольких кусков не брать.</param>
    /// <param name="calm">Дождаться, пока то, что смотрят сейчас, перестанет нуждаться в сети.</param>
    /// <param name="stop">Прекратить.</param>
    public async Task Warm(long chatId, ItemCard item, int most, Func<CancellationToken, Task> calm, CancellationToken stop)
    {
        for (var part = 0; part < item.Parts && most > 0; part++)
        {
            var name = DocName.Data(item.Id, part);
            if (outbox.Find(name) is not null) continue;
            var length = SealedSize(item, part);
            var count = (int)((length + SealedFormat.Segment - 1) / SealedFormat.Segment);
            var order = Enumerable.Range(0, Math.Min(Start, count)).Append(count - 1).Concat(Enumerable.Range(0, count)).Distinct().Where(segment => !cache.Has(name, segment)).Take(most).ToList();
            most -= order.Count;
            if (order.Count == 0) continue;
            if (catalog.Find(chatId)?.Files.GetValueOrDefault(name.ToString()) is not (> 0 and var message)) return;
            depot.Hold(chatId, message);
            try
            {
                foreach (var segment in order)
                {
                    await calm(stop).ConfigureAwait(false);
                    // Плеер мог взять этот кусок сам.
                    if (cache.Has(name, segment)) continue;
                    var start = (long)segment * SealedFormat.Segment;
                    cache.Write(name, segment, await depot.Read(chatId, message, start, (int)Math.Min(SealedFormat.Segment, length - start), stop, isQuiet: true).ConfigureAwait(false));
                }
            }
            finally
            {
                depot.Release(chatId, message).Watch("Уборка после скачанного заранее");
            }
        }
    }

    /// <summary>Столько кусков в начале нужно, чтобы видео пошло без запинки.</summary>
    public const int Start = 4;

    /// <summary>Оригинал уже на этом компьютере: скачивать ничего не придётся.</summary>
    public bool IsHere(ItemCard item) => Enumerable.Range(0, item.Parts).All(part => outbox.Find(DocName.Data(item.Id, part)) is not null || cache.Has(DocName.Data(item.Id, part), SealedSize(item, part)));

    private static long SealedSize(ItemCard item, int part) => SealedFormat.SealedLength(part < item.Parts - 1 ? item.Part : item.Size - item.Part * (item.Parts - 1));

    private sealed class Part(DocName name, long length, Func<DocName, long> messageOf, long chatId, Outbox outbox, Cache cache, IDepot depot, bool isPassing) : ISegmentSource, IDisposable
    {
        /// <summary>Столько кусков готовится заранее, чтобы видео не спотыкалось.</summary>
        private const int Ahead = 3;

        /// <summary>Скачивает кто-то один: либо то, что нужно сейчас, либо запас на будущее.</summary>
        private readonly SemaphoreSlim line = new(1, 1);

        private readonly CancellationTokenSource closing = new();
        private readonly string? waiting = outbox.Find(name);

        /// <summary>Запас, который не попадёт в кеш. Отсюда его и заберут.</summary>
        private readonly ConcurrentDictionary<int, byte[]> spare = new();

        /// <summary>Первый кусок читают дважды: сначала ради заголовка, потом целиком. Кеша, который бы его придержал, здесь нет.</summary>
        private byte[]? first;


        private volatile int wanted;
        private long message;

        public long Length => length;

        public ReadOnlyMemory<byte> Read(int segment, CancellationToken stop)
        {
            wanted = segment;
            if (Local(segment) is { } ready)
            {
                Prepare(segment + 1);
                return ready;
            }
            using var either = CancellationTokenSource.CreateLinkedTokenSource(stop, closing.Token);
            var data = Task.Run(() => Fetch(segment, either.Token), either.Token).GetAwaiter().GetResult();
            if (isPassing && segment == 0) first = data;
            Prepare(segment + 1);
            return data;
        }

        private byte[]? Local(int segment)
        {
            if (waiting is not null && File.Exists(waiting))
            {
                using var file = new FileStream(waiting, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete);
                file.Position = (long)segment * SealedFormat.Segment;
                var data = new byte[SizeOf(segment)];
                file.ReadExactly(data);
                return data;
            }
            if (segment == 0 && Interlocked.Exchange(ref first, null) is { } again) return again;
            return spare.TryRemove(segment, out var ahead) ? ahead : cache.Read(name, segment);
        }

        private bool Has(int segment) => spare.ContainsKey(segment) || cache.Read(name, segment) is not null;

        private int SizeOf(int segment) => (int)Math.Min(SealedFormat.Segment, length - (long)segment * SealedFormat.Segment);

        private async Task<byte[]> Fetch(int segment, CancellationToken stop, bool isAhead = false)
        {
            await line.WaitAsync(stop).ConfigureAwait(false);
            try
            {
                if (!isAhead)
                {
                    if (Local(segment) is { } ready) return ready;
                }
                // Пока стояли в очереди, кусок уже запасли или даже отдали. Забирать его из запаса здесь нельзя: он для того, кто читает.
                else if (segment <= wanted || Has(segment)) return [];
                if (message == 0)
                {
                    if (messageOf(name) is not (> 0 and var known)) throw new TdError(404, "Not Found");
                    depot.Hold(chatId, message = known);
                }
                var data = await depot.Read(chatId, message, (long)segment * SealedFormat.Segment, SizeOf(segment), stop).ConfigureAwait(false);
                if (!isPassing) cache.Write(name, segment, data);
                else if (isAhead) spare[segment] = data;
                // Прочитали до конца, и копия, которую держит библиотека, больше не нужна: у большого видео таких частей несколько.
                if (isPassing && SizeOf(segment) + (long)segment * SealedFormat.Segment == length) Release();
                return data;
            }
            finally
            {
                line.Release();
            }
        }

        /// <summary>Тихо скачивает несколько следующих кусков, если сейчас никто ничего не ждёт.</summary>
        private void Prepare(int segment)
        {
            if (waiting is not null || line.CurrentCount == 0) return;
            _ = Task.Run(async () =>
            {
                try
                {
                    for (var next = segment; next <= wanted + Ahead && next >= wanted && (long)next * SealedFormat.Segment < length; next++)
                        await Fetch(next, closing.Token, isAhead: true).ConfigureAwait(false);
                }
                catch (Exception e) when (e is OperationCanceledException or TdError or ObjectDisposedException)
                {
                    // Понадобится кусок — плеер попросит его сам.
                }
            });
        }

        public bool Discard(int segment) => cache.Discard(name, segment);

        public void Dispose()
        {
            closing.Cancel();
            spare.Clear();
            Release();
        }

        private void Release()
        {
            if (Interlocked.Exchange(ref message, 0) is not 0 and var held) depot.Release(chatId, held).Watch("Уборка после просмотра");
        }
    }
}
