using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Serialization;
using MediaSafe.Crypto;

namespace MediaSafe.Storage;

/// <summary>
/// Набранные, но не отправленные сообщения. Архив запирается сам, и без этого недописанное пропадало бы. Здесь оно
/// дожидается зашифрованным ключом архива.
/// </summary>
public sealed class TypedStore(string path, KeyStore keys)
{
    private static readonly byte[] Bound = "mediasafe/v1/typed"u8.ToArray();

    /// <summary>Пусто, если архив заперт или запись сделана другим ключом.</summary>
    public Dictionary<string, string> Load()
    {
        using var archive = keys.Lease();
        if (archive is null || !File.Exists(path)) return [];
        var key = archive.For(KeyPurpose.Catalog);
        try
        {
            return JsonSerializer.Deserialize(Opener.Open(File.ReadAllBytes(path), key, Bound), TypedJson.Default.Texts) ?? [];
        }
        catch (Exception e) when (e is IOException or JsonException or SealBrokenException or UnauthorizedAccessException)
        {
            return [];
        }
        finally
        {
            CryptographicOperations.ZeroMemory(key);
        }
    }

    public void Save(Dictionary<string, string> texts)
    {
        using var archive = keys.Lease();
        if (archive is null) return;
        var key = archive.For(KeyPurpose.Catalog);
        try
        {
            if (texts.Count == 0) File.Delete(path);
            else SafeFile.Write(path, Sealer.Seal(JsonSerializer.SerializeToUtf8Bytes(texts, TypedJson.Default.Texts), key, Bound));
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            ErrorLog.Write("Черновик сообщения", e);
        }
        finally
        {
            CryptographicOperations.ZeroMemory(key);
        }
    }
}

[JsonSerializable(typeof(Dictionary<string, string>), TypeInfoPropertyName = "Texts")]
internal sealed partial class TypedJson : JsonSerializerContext;
