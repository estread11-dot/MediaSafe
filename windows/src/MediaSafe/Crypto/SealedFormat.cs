using System.Buffers.Binary;
using System.Security.Cryptography;

namespace MediaSafe.Crypto;

/// <summary>Данные повреждены, подменены или зашифрованы другим ключом. Показывать их нельзя.</summary>
public sealed class SealBrokenException() : Exception("Данные повреждены или зашифрованы другим ключом");

/// <summary>
/// Разметка зашифрованного потока AES256_GCM_HKDF_1MB из библиотеки Google Tink: заголовок и куски по мегабайту,
/// у каждого своя метка подлинности. Любой кусок можно открыть отдельно, поэтому видео перематывается,
/// не расшифровываясь целиком.
/// </summary>
public static class SealedFormat
{
    /// <summary>Кусок шифротекста вместе с меткой.</summary>
    public const int Segment = 1 << 20;

    /// <summary>
    /// Столько открытых данных помещается в одно сообщение. С запасом меньше предела Telegram, поэтому архив
    /// работает и без подписки Premium.
    /// </summary>
    public const long PartSize = 1900L * 1024 * 1024;

    public const int Tag = 16;
    public const int Header = 1 + Salt + Prefix;
    internal const int Salt = 32;
    internal const int Prefix = 7;

    /// <summary>Сколько открытых байтов помещается в первый кусок и в остальные.</summary>
    internal const int FirstRoom = Segment - Header - Tag;
    internal const int Room = Segment - Tag;

    /// <summary>Размер зашифрованного потока для открытых данных такого размера.</summary>
    public static long SealedLength(long plain) => Header + plain + Tag * Segments(plain);

    /// <summary>Размер открытых данных. Отрицательный, если такого потока быть не может.</summary>
    public static long PlainLength(long sealedLength)
    {
        var segments = Math.Max(1, (sealedLength + Segment - 1) / Segment);
        return sealedLength - Header - Tag * segments;
    }

    public static long Segments(long plain) => plain <= FirstRoom ? 1 : 1 + (plain - FirstRoom + Room - 1) / Room;

    /// <summary>В каком куске лежит открытый байт и какой он там по счёту.</summary>
    public static (int Segment, int Offset) Locate(long plain) => plain < FirstRoom
        ? (0, (int)plain)
        : ((int)(1 + (plain - FirstRoom) / Room), (int)((plain - FirstRoom) % Room));

    internal static AesGcm Cipher(ReadOnlySpan<byte> key, ReadOnlySpan<byte> header, ReadOnlySpan<byte> bound)
    {
        Span<byte> own = stackalloc byte[32];
        HKDF.DeriveKey(HashAlgorithmName.SHA256, key, own, header.Slice(1, Salt), bound);
        try
        {
            return new AesGcm(own, Tag);
        }
        finally
        {
            CryptographicOperations.ZeroMemory(own);
        }
    }

    /// <summary>Nonce куска: начало из заголовка, номер куска и признак последнего.</summary>
    internal static void Nonce(Span<byte> nonce, ReadOnlySpan<byte> header, int segment, bool last)
    {
        header.Slice(1 + Salt, Prefix).CopyTo(nonce);
        BinaryPrimitives.WriteUInt32BigEndian(nonce[Prefix..], (uint)segment);
        nonce[^1] = last ? (byte)1 : (byte)0;
    }
}
