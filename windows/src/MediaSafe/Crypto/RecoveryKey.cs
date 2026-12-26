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
/// Главный ключ, завёрнутый паролем: для другого устройства и на случай поломки этого. Одна и та же строка
/// лежит в файле .mskey и в QR-коде. Без пароля она бесполезна.
/// </summary>
public static class RecoveryKey
{
    private const string Mark = "MSKEY1";
    private const int SaltSize = 16, NonceSize = 12;

    public static string Wrap(ArchiveKey key, string password, PasswordCost? cost = null)
    {
        cost ??= PasswordCost.Usual;
        var salt = RandomNumberGenerator.GetBytes(SaltSize);
        var nonce = RandomNumberGenerator.GetBytes(NonceSize);
        var head = string.Create(CultureInfo.InvariantCulture, $"{Mark}.{Base64Url.EncodeToString(salt)}.{cost.MemoryKb}.{cost.Passes}.{cost.Lanes}");
        var wrapped = new byte[ArchiveKey.Size + SealedFormat.Tag];
        var lid = Stretch(password, salt, cost);
        try
        {
            using var cipher = new AesGcm(lid, SealedFormat.Tag);
            key.Expose(master =>
            {
                cipher.Encrypt(nonce, master, wrapped.AsSpan(0, ArchiveKey.Size), wrapped.AsSpan(ArchiveKey.Size), Encoding.UTF8.GetBytes(head));
                return true;
            });
        }
        finally
        {
            CryptographicOperations.ZeroMemory(lid);
        }
        return $"{head}.{Base64Url.EncodeToString(nonce)}.{Base64Url.EncodeToString(wrapped)}";
    }

    /// <summary>Похожа ли строка на ключ восстановления. Пароль для этого не нужен.</summary>
    public static bool Looks(string text) => Read(text) is not null;

    /// <summary>Null, если пароль неверный или запись испорчена: отличить одно от другого нельзя.</summary>
    public static ArchiveKey? Unwrap(string text, string password)
    {
        if (Read(text) is not { } record) return null;
        var lid = Stretch(password, record.Salt, record.Cost);
        var master = GC.AllocateArray<byte>(ArchiveKey.Size, pinned: true);
        try
        {
            using var cipher = new AesGcm(lid, SealedFormat.Tag);
            cipher.Decrypt(record.Nonce, record.Wrapped.AsSpan(0, ArchiveKey.Size), record.Wrapped.AsSpan(ArchiveKey.Size), master, Encoding.UTF8.GetBytes(record.Head));
            return new ArchiveKey(master);
        }
        catch (AuthenticationTagMismatchException)
        {
            return null;
        }
        finally
        {
            CryptographicOperations.ZeroMemory(lid);
            CryptographicOperations.ZeroMemory(master);
        }
    }

    private sealed record Written(string Head, byte[] Salt, PasswordCost Cost, byte[] Nonce, byte[] Wrapped);

    private static Written? Read(string text)
    {
        var fields = text.Trim().Split('.');
        if (fields is not [Mark, var salt, var memory, var passes, var lanes, var nonce, var wrapped]) return null;
        try
        {
            var cost = new PasswordCost(int.Parse(memory, NumberStyles.None, CultureInfo.InvariantCulture), int.Parse(passes, NumberStyles.None, CultureInfo.InvariantCulture), int.Parse(lanes, NumberStyles.None, CultureInfo.InvariantCulture));
            var record = new Written(string.Join('.', fields[..5]), Base64Url.DecodeFromChars(salt), cost, Base64Url.DecodeFromChars(nonce), Base64Url.DecodeFromChars(wrapped));
            return cost.IsSane && record.Salt.Length == SaltSize && record.Nonce.Length == NonceSize && record.Wrapped.Length == ArchiveKey.Size + SealedFormat.Tag ? record : null;
        }
        catch (Exception e) when (e is FormatException or OverflowException)
        {
            return null;
        }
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
