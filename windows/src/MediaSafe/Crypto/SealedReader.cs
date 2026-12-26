using System.Security.Cryptography;

namespace MediaSafe.Crypto;

/// <summary>Откуда берутся куски шифротекста: из кеша на диске, а чего там нет, из Telegram.</summary>
public interface ISegmentSource
{
    /// <summary>Размер всего зашифрованного потока.</summary>
    long Length { get; }

    /// <summary>Кусок целиком, у первого вместе с заголовком. Может ждать сеть.</summary>
    ReadOnlyMemory<byte> Read(int segment, CancellationToken stop);

    /// <summary>Кусок не прошёл проверку. Правда, если испортилась местная копия и его стоит взять заново.</summary>
    bool Discard(int segment);
}

/// <summary>
/// Оригинал как обычный поток с перемоткой. Расшифрованными держатся только несколько последних кусков,
/// и только в памяти: просмотрщик и плеер получают данные, на диск ничего открытого не попадает.
/// </summary>
public sealed class SealedReader : Stream
{
    /// <summary>Плеер то и дело возвращается к началу файла и к таблицам в конце. Чтобы не открывать их снова, помним несколько кусков.</summary>
    private const int Kept = 6;

    private readonly List<Part> parts = [];
    private readonly LinkedList<(int Part, int Segment, byte[] Plain, int Size)> recent = [];
    private readonly CancellationTokenSource closing = new();
    private readonly Lock gate = new();
    private readonly byte[] key = GC.AllocateArray<byte>(32, pinned: true);
    private readonly Func<int, byte[]> bound;
    private long position;

    /// <param name="sources">Части оригинала по порядку.</param>
    /// <param name="key">Рабочий ключ. Поток хранит свою копию и стирает её, когда закрывается.</param>
    /// <param name="bound">Связанные данные части с таким номером.</param>
    public SealedReader(IReadOnlyList<ISegmentSource> sources, ReadOnlySpan<byte> key, Func<int, byte[]> bound)
    {
        key.CopyTo(this.key);
        this.bound = bound;
        foreach (var source in sources)
        {
            var plain = SealedFormat.PlainLength(source.Length);
            if (plain < 0) throw new SealBrokenException();
            parts.Add(new Part(source, Length));
            Length += plain;
        }
    }

    /// <summary>Часть оригинала. Её заголовок читается, только когда до неё дошла очередь.</summary>
    private sealed class Part(ISegmentSource source, long start)
    {
        public ISegmentSource Source { get; } = source;
        public long Start { get; } = start;
        public Opener? Opener { get; set; }
    }

    public override long Length { get; }
    public override bool CanRead => true;
    public override bool CanSeek => true;
    public override bool CanWrite => false;

    public override long Position
    {
        get => position;
        set => position = Math.Max(0, value);
    }

    public override int Read(byte[] buffer, int offset, int count) => Read(buffer.AsSpan(offset, count));

    public override int Read(Span<byte> buffer)
    {
        try
        {
            return Take(buffer);
        }
        catch (Exception e)
        {
            Failure = e;
            throw;
        }
    }

    /// <summary>Почему не вышло прочитать в последний раз. Плеер Windows причину не передаёт, поэтому её помнит поток.</summary>
    public Exception? Failure { get; private set; }

    private int Take(Span<byte> buffer)
    {
        lock (gate)
        {
            ObjectDisposedException.ThrowIf(closing.IsCancellationRequested, this);
            if (position >= Length || buffer.IsEmpty) return 0;
            var number = parts.Count - 1;
            while (parts[number].Start > position) number--;
            var (segment, offset) = SealedFormat.Locate(position - parts[number].Start);
            var (plain, size) = Segment(number, segment);
            var count = Math.Min(buffer.Length, size - offset);
            plain.AsSpan(offset, count).CopyTo(buffer);
            position += count;
            return count;
        }
    }

    private Opener Meet(int part)
    {
        var source = parts[part].Source;
        var first = source.Read(0, closing.Token);
        if (first.Length < SealedFormat.Header) throw new SealBrokenException();
        return new Opener(first.Span[..SealedFormat.Header], source.Length, key, bound(part));
    }

    private (byte[] Plain, int Size) Segment(int part, int segment)
    {
        for (var node = recent.First; node is not null; node = node.Next)
        {
            if (node.Value.Part != part || node.Value.Segment != segment) continue;
            recent.Remove(node);
            recent.AddFirst(node);
            return (node.Value.Plain, node.Value.Size);
        }
        byte[] plain;
        if (recent.Count < Kept) plain = GC.AllocateUninitializedArray<byte>(SealedFormat.Room, pinned: true);
        else
        {
            plain = recent.Last!.Value.Plain;
            recent.RemoveLast();
        }
        // Если кусок испорчен, наружу уйдёт отказ, а не данные.
        int size;
        try
        {
            size = Unseal(part, segment, plain);
        }
        catch (SealBrokenException) when (Forget(part, segment))
        {
            size = Unseal(part, segment, plain);
        }
        recent.AddFirst((part, segment, plain, size));
        return (plain, size);
    }

    private int Unseal(int part, int segment, byte[] plain) =>
        (parts[part].Opener ??= Meet(part)).Open(segment, parts[part].Source.Read(segment, closing.Token).Span, plain);

    /// <summary>
    /// Кусок не прошёл проверку. Если он взят из местной копии, она стирается, и кусок стоит скачать заново.
    /// Испорченным мог оказаться и заголовок, а он лежит в самом первом куске.
    /// </summary>
    private bool Forget(int part, int segment)
    {
        var again = parts[part].Source.Discard(segment) | (segment != 0 && parts[part].Source.Discard(0));
        parts[part].Opener?.Dispose();
        parts[part].Opener = null;
        return again;
    }

    public override long Seek(long offset, SeekOrigin origin) => Position = origin switch
    {
        SeekOrigin.Begin => offset,
        SeekOrigin.Current => position + offset,
        _ => Length + offset,
    };

    public override void Flush()
    {
    }

    public override void SetLength(long value) => throw new NotSupportedException();
    public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();

    protected override void Dispose(bool disposing)
    {
        if (disposing && !closing.IsCancellationRequested)
        {
            // Чтение могло застрять в ожидании сети. Сначала отпускаем его, потом стираем открытое.
            closing.Cancel();
            lock (gate)
            {
                foreach (var item in recent) CryptographicOperations.ZeroMemory(item.Plain);
                recent.Clear();
                CryptographicOperations.ZeroMemory(key);
                foreach (var part in parts)
                {
                    part.Opener?.Dispose();
                    (part.Source as IDisposable)?.Dispose();
                }
            }
        }
        base.Dispose(disposing);
    }
}
