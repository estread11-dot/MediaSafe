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
    public SealedReader Open(long chatId, ItemCard item)
    {
        var key = keys.Key ?? throw new InvalidOperationException("Архив заперт");
        var sources = Enumerable.Range(0, item.Parts).Select(part =>
        {
            return (ISegmentSource)new Part(DocName.Data(item.Id, part), SealedSize(item, part), name => catalog.Find(chatId)?.Files.GetValueOrDefault(name.ToString()) ?? 0, chatId, outbox, cache, depot);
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

    /// <summary>Оригинал уже на этом компьютере: скачивать ничего не придётся.</summary>
    public bool IsHere(ItemCard item) => Enumerable.Range(0, item.Parts).All(part => outbox.Find(DocName.Data(item.Id, part)) is not null || cache.Has(DocName.Data(item.Id, part), SealedSize(item, part)));

    private static long SealedSize(ItemCard item, int part) => SealedFormat.SealedLength(part < item.Parts - 1 ? item.Part : item.Size - item.Part * (item.Parts - 1));

    private sealed class Part(DocName name, long length, Func<DocName, long> messageOf, long chatId, Outbox outbox, Cache cache, IDepot depot) : ISegmentSource, IDisposable
    {
        /// <summary>Столько кусков готовится заранее, чтобы видео не спотыкалось.</summary>
        private const int Ahead = 3;

        /// <summary>Скачивает кто-то один: либо то, что нужно сейчас, либо запас на будущее.</summary>
        private readonly SemaphoreSlim line = new(1, 1);

        private readonly CancellationTokenSource closing = new();
        private readonly string? waiting = outbox.Find(name);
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
            return cache.Read(name, segment);
        }

        private int SizeOf(int segment) => (int)Math.Min(SealedFormat.Segment, length - (long)segment * SealedFormat.Segment);

        private async Task<byte[]> Fetch(int segment, CancellationToken stop)
        {
            await line.WaitAsync(stop).ConfigureAwait(false);
            try
            {
                if (cache.Read(name, segment) is { } ready) return ready;
                if (message == 0)
                {
                    if (messageOf(name) is not (> 0 and var known)) throw new TdError(404, "Not Found");
                    depot.Hold(chatId, message = known);
                }
                var data = await depot.Read(chatId, message, (long)segment * SealedFormat.Segment, SizeOf(segment), stop).ConfigureAwait(false);
                cache.Write(name, segment, data);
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
                        if (cache.Read(name, next) is null) await Fetch(next, closing.Token).ConfigureAwait(false);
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
            if (message != 0) depot.Release(chatId, message).Watch("Уборка после просмотра");
        }
    }
}
