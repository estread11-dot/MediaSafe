using System.Security.Cryptography;

namespace MediaSafe.Crypto;

/// <summary>Шифрует данные по мере поступления. Поток закончен, только когда вызван <see cref="Finish"/>.</summary>
public sealed class Sealer : IDisposable
{
    private readonly Stream output;
    private readonly AesGcm cipher;
    private readonly byte[] header = new byte[SealedFormat.Header];
    private readonly byte[] open = GC.AllocateArray<byte>(SealedFormat.Room, pinned: true);
    private readonly byte[] closed = new byte[SealedFormat.Segment];
    private int filled;
    private int segment;
    private bool finished;

    /// <param name="output">Куда пишется шифротекст.</param>
    /// <param name="key">Рабочий ключ.</param>
    /// <param name="bound">Связанные данные: место файла в архиве.</param>
    public Sealer(Stream output, ReadOnlySpan<byte> key, ReadOnlySpan<byte> bound)
    {
        this.output = output;
        header[0] = SealedFormat.Header;
        RandomNumberGenerator.Fill(header.AsSpan(1));
        cipher = SealedFormat.Cipher(key, header, bound);
        output.Write(header);
    }

    private int Room => segment == 0 ? SealedFormat.FirstRoom : SealedFormat.Room;

    public void Write(ReadOnlySpan<byte> data)
    {
        ObjectDisposedException.ThrowIf(finished, this);
        while (!data.IsEmpty)
        {
            // Полный кусок не спешим закрывать: он может оказаться последним, а это записано в его nonce.
            if (filled == Room) Close(last: false);
            var part = data[..Math.Min(data.Length, Room - filled)];
            part.CopyTo(open.AsSpan(filled));
            filled += part.Length;
            data = data[part.Length..];
        }
    }

    public void Finish()
    {
        ObjectDisposedException.ThrowIf(finished, this);
        Close(last: true);
        finished = true;
    }

    private void Close(bool last)
    {
        Span<byte> nonce = stackalloc byte[12];
        SealedFormat.Nonce(nonce, header, segment, last);
        cipher.Encrypt(nonce, open.AsSpan(0, filled), closed.AsSpan(0, filled), closed.AsSpan(filled, SealedFormat.Tag));
        output.Write(closed, 0, filled + SealedFormat.Tag);
        filled = 0;
        segment = checked(segment + 1);
    }

    public void Dispose()
    {
        finished = true;
        cipher.Dispose();
        CryptographicOperations.ZeroMemory(open);
    }

    /// <summary>Шифрует небольшие данные целиком в памяти.</summary>
    public static byte[] Seal(ReadOnlySpan<byte> data, ReadOnlySpan<byte> key, ReadOnlySpan<byte> bound)
    {
        var output = new MemoryStream(checked((int)SealedFormat.SealedLength(data.Length)));
        using var sealer = new Sealer(output, key, bound);
        sealer.Write(data);
        sealer.Finish();
        return output.ToArray();
    }
}
