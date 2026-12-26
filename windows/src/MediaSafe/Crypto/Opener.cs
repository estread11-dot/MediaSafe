using System.Security.Cryptography;

namespace MediaSafe.Crypto;

/// <summary>Открывает куски зашифрованного потока в любом порядке. Непроверенные данные наружу не выходят.</summary>
public sealed class Opener : IDisposable
{
    private readonly AesGcm cipher;
    private readonly byte[] header;
    private readonly long sealedLength;
    private readonly int segments;

    /// <param name="header">Первые <see cref="SealedFormat.Header"/> байт потока.</param>
    /// <param name="sealedLength">Размер всего потока.</param>
    /// <param name="key">Рабочий ключ.</param>
    /// <param name="bound">Связанные данные: те же, что при шифровании.</param>
    public Opener(ReadOnlySpan<byte> header, long sealedLength, ReadOnlySpan<byte> key, ReadOnlySpan<byte> bound)
    {
        PlainLength = SealedFormat.PlainLength(sealedLength);
        if (header.Length != SealedFormat.Header || header[0] != SealedFormat.Header || PlainLength < 0) throw new SealBrokenException();
        this.header = header.ToArray();
        this.sealedLength = sealedLength;
        segments = checked((int)((sealedLength + SealedFormat.Segment - 1) / SealedFormat.Segment));
        cipher = SealedFormat.Cipher(key, header, bound);
    }

    public long PlainLength { get; }

    /// <summary>Открывает кусок. Возвращает, сколько открытых байтов легло в <paramref name="plain"/>.</summary>
    /// <param name="segment">Номер куска.</param>
    /// <param name="data">Весь кусок, как он лежит в потоке; у первого вместе с заголовком.</param>
    /// <param name="plain">Куда положить открытые данные.</param>
    public int Open(int segment, ReadOnlySpan<byte> data, Span<byte> plain)
    {
        var expected = Math.Min(SealedFormat.Segment, sealedLength - (long)segment * SealedFormat.Segment);
        if (segment < 0 || segment >= segments || data.Length != expected) throw new SealBrokenException();
        if (segment == 0) data = data[SealedFormat.Header..];
        if (data.Length < SealedFormat.Tag) throw new SealBrokenException();
        var size = data.Length - SealedFormat.Tag;
        Span<byte> nonce = stackalloc byte[12];
        SealedFormat.Nonce(nonce, header, segment, last: segment == segments - 1);
        try
        {
            cipher.Decrypt(nonce, data[..size], data[size..], plain[..size]);
        }
        catch (AuthenticationTagMismatchException)
        {
            throw new SealBrokenException();
        }
        return size;
    }

    public void Dispose() => cipher.Dispose();

    /// <summary>Открывает небольшие данные целиком в памяти.</summary>
    public static byte[] Open(ReadOnlySpan<byte> data, ReadOnlySpan<byte> key, ReadOnlySpan<byte> bound)
    {
        if (data.Length < SealedFormat.Header + SealedFormat.Tag) throw new SealBrokenException();
        using var opener = new Opener(data[..SealedFormat.Header], data.Length, key, bound);
        var plain = new byte[opener.PlainLength];
        var done = 0;
        for (var segment = 0; segment < opener.segments; segment++)
        {
            var start = segment * SealedFormat.Segment;
            done += opener.Open(segment, data[start..Math.Min(data.Length, start + SealedFormat.Segment)], plain.AsSpan(done));
        }
        return plain;
    }
}
