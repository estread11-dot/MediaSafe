using System.Security.Cryptography;
using System.Text;

namespace MediaSafe.Crypto;

/// <summary>Для чего нужен рабочий ключ. Названия входят в формат архива, менять их нельзя.</summary>
public enum KeyPurpose { Content, Card, Catalog, Fingerprint }

/// <summary>
/// Главный ключ архива. Сам он ничего не шифрует: из него выводятся рабочие ключи. На диск и в Telegram
/// он в открытом виде не попадает, а при блокировке программы стирается из памяти.
/// </summary>
public sealed class ArchiveKey : IDisposable
{
    public const int Size = 32;

    private readonly byte[] master;

    public ArchiveKey(ReadOnlySpan<byte> master)
    {
        if (master.Length != Size) throw new ArgumentException("Главный ключ должен занимать 32 байта", nameof(master));
        // Закреплённый массив сборщик мусора не копирует с места на место, поэтому стереть его можно целиком.
        this.master = GC.AllocateArray<byte>(Size, pinned: true);
        master.CopyTo(this.master);
    }

    public bool IsErased { get; private set; }

    public static ArchiveKey Create()
    {
        Span<byte> fresh = stackalloc byte[Size];
        RandomNumberGenerator.Fill(fresh);
        try
        {
            return new ArchiveKey(fresh);
        }
        finally
        {
            CryptographicOperations.ZeroMemory(fresh);
        }
    }

    /// <summary>Отдельная копия для долгой работы. Она переживёт блокировку, а стереть её обязан тот, кто взял.</summary>
    public ArchiveKey Copy() => Expose(master => new ArchiveKey(master));

    /// <summary>Рабочий ключ. Кто его взял, тот и стирает.</summary>
    public byte[] For(KeyPurpose purpose)
    {
        ObjectDisposedException.ThrowIf(IsErased, this);
        var key = GC.AllocateArray<byte>(Size, pinned: true);
        HKDF.DeriveKey(HashAlgorithmName.SHA256, master, key, [], Encoding.UTF8.GetBytes($"mediasafe/v1/{purpose.ToString().ToLowerInvariant()}"));
        return key;
    }

    /// <summary>Отдаёт главный ключ тому, кто его завернёт. Копия стирается сразу после работы.</summary>
    public T Expose<T>(Func<byte[], T> work)
    {
        ObjectDisposedException.ThrowIf(IsErased, this);
        var copy = GC.AllocateArray<byte>(Size, pinned: true);
        master.CopyTo(copy, 0);
        try
        {
            return work(copy);
        }
        finally
        {
            CryptographicOperations.ZeroMemory(copy);
        }
    }

    public void Dispose()
    {
        IsErased = true;
        CryptographicOperations.ZeroMemory(master);
    }

    /// <summary>Чтобы ключ не попал в журнал, если кто-то выведет объект целиком.</summary>
    public override string ToString() => IsErased ? "Ключ стёрт" : "Ключ архива";
}
