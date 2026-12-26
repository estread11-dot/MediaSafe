using System.Collections.Immutable;
using System.Text.Json;
using System.Text.Json.Serialization;
using MediaSafe.Crypto;
using MediaSafe.Storage;

namespace MediaSafe.Work;

[JsonSerializable(typeof(ImmutableArray<ImportJob>))]
internal sealed partial class LedgerJson : JsonSerializerContext;

/// <summary>
/// Что пользователь выбрал, а программа ещё не приняла. Компьютер может перезагрузиться посреди работы, и
/// без этой записи человек думал бы, что в архив попало всё. Названия и пути зашифрованы ключом архива.
/// </summary>
public sealed class Ledger(string path)
{
    private static readonly byte[] Bound = "mediasafe/v1/import"u8.ToArray();

    internal ImmutableArray<ImportJob> Read(ArchiveKey archive)
    {
        if (!File.Exists(path)) return [];
        var key = archive.For(KeyPurpose.Catalog);
        try
        {
            return JsonSerializer.Deserialize(Opener.Open(File.ReadAllBytes(path), key, Bound), LedgerJson.Default.ImmutableArrayImportJob);
        }
        catch (Exception e) when (e is SealBrokenException or JsonException or IOException or UnauthorizedAccessException)
        {
            ErrorLog.Write("Список выбранных файлов", e);
            return [];
        }
        finally
        {
            System.Security.Cryptography.CryptographicOperations.ZeroMemory(key);
        }
    }

    internal void Write(ArchiveKey archive, IReadOnlyCollection<ImportJob> jobs)
    {
        var key = archive.For(KeyPurpose.Catalog);
        try
        {
            if (jobs.Count == 0) File.Delete(path);
            else SafeFile.Write(path, Sealer.Seal(JsonSerializer.SerializeToUtf8Bytes([.. jobs], LedgerJson.Default.ImmutableArrayImportJob), key, Bound));
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            // Работа идёт и без записи, а следующая попытка будет уже через один файл.
            ErrorLog.Write("Список выбранных файлов", e);
        }
        finally
        {
            System.Security.Cryptography.CryptographicOperations.ZeroMemory(key);
        }
    }
}
