using System.Security.Cryptography;

namespace MediaSafe.Crypto;

/// <summary>
/// Главный ключ, завёрнутый паролем: для другого устройства и на случай поломки этого. Он лежит в файле .mskey. Без
/// пароля файл бесполезен.
/// </summary>
public static class RecoveryKey
{
    private const string Mark = "MSKEY1";

    public static string Wrap(ArchiveKey key, string password, PasswordCost? cost = null) =>
        key.Expose(master => PasswordSeal.Seal(Mark, master, password, cost ?? PasswordCost.Usual));

    /// <summary>Похожа ли строка на ключ восстановления. Пароль для этого не нужен.</summary>
    public static bool Looks(string text) => PasswordSeal.SizeOf(Mark, text) == ArchiveKey.Size;

    /// <summary>Null, если пароль неверный или запись испорчена.</summary>
    public static ArchiveKey? Unwrap(string text, string password)
    {
        if (!Looks(text) || PasswordSeal.Open(Mark, text, password) is not { } master) return null;
        try
        {
            return new ArchiveKey(master);
        }
        finally
        {
            CryptographicOperations.ZeroMemory(master);
        }
    }
}
