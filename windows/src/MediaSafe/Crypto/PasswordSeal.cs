using System.Buffers.Text;
using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using Org.BouncyCastle.Crypto.Generators;
using Org.BouncyCastle.Crypto.Parameters;

namespace MediaSafe.Crypto;

/// <summary>Насколько тяжело перебирать пароли. Записывается рядом с ключом, поэтому потом её можно усилить.</summary>
public sealed record PasswordCost(int MemoryKb, int Passes, int Lanes)
{
    public static PasswordCost Usual { get; } = new(64 * 1024, 3, 1);

    /// <summary>Строка приходит извне. Нелепые значения не должны ни ослабить ключ, ни повесить программу.</summary>
    public bool IsSane => MemoryKb is >= 8 * 1024 and <= 1024 * 1024 && Passes is >= 1 and <= 20 && Lanes is >= 1 and <= 8;
}

/// <summary>
/// Короткая запись под паролем: её можно положить в файл или показать QR-кодом. Метка в начале говорит, что внутри, и
/// защищена вместе с содержимым: одну запись не выдать за другую.
/// </summary>
public static class PasswordSeal
{
    private const int SaltSize = 16, NonceSize = 12;

    public static string Seal(string mark, ReadOnlySpan<byte> plain, string password, PasswordCost cost)
    {
        var salt = RandomNumberGenerator.GetBytes(SaltSize);
        var nonce = RandomNumberGenerator.GetBytes(NonceSize);
        var head = string.Create(CultureInfo.InvariantCulture, $"{mark}.{Base64Url.EncodeToString(salt)}.{cost.MemoryKb}.{cost.Passes}.{cost.Lanes}");
        var closed = new byte[plain.Length + SealedFormat.Tag];
        var lid = Stretch(password, salt, cost);
        try
        {
            using var cipher = new AesGcm(lid, SealedFormat.Tag);
            cipher.Encrypt(nonce, plain, closed.AsSpan(0, plain.Length), closed.AsSpan(plain.Length), Encoding.UTF8.GetBytes(head));
        }
        finally
        {
            CryptographicOperations.ZeroMemory(lid);
        }
        return $"{head}.{Base64Url.EncodeToString(nonce)}.{Base64Url.EncodeToString(closed)}";
    }

    /// <summary>Сколько байтов внутри. Null, если это не такая запись. Пароль для этого не нужен.</summary>
    public static int? SizeOf(string mark, string text) => Read(mark, text) is { } record ? record.Closed.Length - SealedFormat.Tag : null;

    /// <summary>
    /// Null, если пароль неверный или запись испорчена: отличить одно от другого нельзя. Открытое стирает тот, кто его
    /// попросил.
    /// </summary>
    public static byte[]? Open(string mark, string text, string password)
    {
        if (Read(mark, text) is not { } record) return null;
        var lid = Stretch(password, record.Salt, record.Cost);
        var size = record.Closed.Length - SealedFormat.Tag;
        // Закреплённый массив сборщик мусора не копирует с места на место, поэтому стереть его можно целиком.
        var plain = GC.AllocateArray<byte>(size, pinned: true);
        try
        {
            using var cipher = new AesGcm(lid, SealedFormat.Tag);
            cipher.Decrypt(record.Nonce, record.Closed.AsSpan(0, size), record.Closed.AsSpan(size), plain, Encoding.UTF8.GetBytes(record.Head));
            return plain;
        }
        catch (AuthenticationTagMismatchException)
        {
            return null;
        }
        finally
        {
            CryptographicOperations.ZeroMemory(lid);
        }
    }

    private sealed record Written(string Head, byte[] Salt, PasswordCost Cost, byte[] Nonce, byte[] Closed);

    private static Written? Read(string mark, string text)
    {
        var fields = text.Trim().Split('.');
        if (fields is not [var known, var salt, var memory, var passes, var lanes, var nonce, var closed] || known != mark) return null;
        try
        {
            var cost = new PasswordCost(Number(memory), Number(passes), Number(lanes));
            var record = new Written(string.Join('.', fields[..5]), Base64Url.DecodeFromChars(salt), cost, Base64Url.DecodeFromChars(nonce), Base64Url.DecodeFromChars(closed));
            return cost.IsSane && record.Salt.Length == SaltSize && record.Nonce.Length == NonceSize && record.Closed.Length > SealedFormat.Tag ? record : null;
        }
        catch (Exception e) when (e is FormatException or OverflowException)
        {
            return null;
        }

        static int Number(string field) => int.Parse(field, NumberStyles.None, CultureInfo.InvariantCulture);
    }

    /// <summary>Argon2id: каждая попытка угадать пароль стоит времени и памяти.</summary>
    private static byte[] Stretch(string password, byte[] salt, PasswordCost cost)
    {
        var letters = Encoding.UTF8.GetBytes(password.Normalize(NormalizationForm.FormC));
        var lid = GC.AllocateArray<byte>(32, pinned: true);
        try
        {
            var generator = new Argon2BytesGenerator();
            generator.Init(new Argon2Parameters.Builder(Argon2Parameters.Argon2id).WithVersion(Argon2Parameters.Version13)
                .WithSalt(salt).WithMemoryAsKB(cost.MemoryKb).WithIterations(cost.Passes).WithParallelism(cost.Lanes).Build());
            generator.GenerateBytes(letters, lid);
            return lid;
        }
        finally
        {
            CryptographicOperations.ZeroMemory(letters);
        }
    }
}
