using System.Security.Cryptography;
using MediaSafe.Crypto;
using MediaSafe.Storage;
using MediaSafe.Vault;

namespace MediaSafe.Work;

/// <summary>
/// Сохраняет обычную, расшифрованную копию туда, куда указал пользователь. Больше нигде программа открытых
/// файлов не пишет, и сама этого никогда не делает.
/// </summary>
public sealed class Saver(Originals originals)
{
    private const int Portion = 1 << 20;

    /// <exception cref="SealBrokenException">Файл повреждён. Недописанная копия стёрта.</exception>
    public async Task Save(long chatId, ItemCard item, string path, Action<double> progress, CancellationToken stop)
    {
        var place = path + ".part";
        await Task.Run(() =>
        {
            var buffer = GC.AllocateUninitializedArray<byte>(Portion, pinned: true);
            var good = false;
            try
            {
                using (var output = new FileStream(place, FileMode.Create, FileAccess.Write, FileShare.None, 1))
                using (var source = originals.Open(chatId, item))
                using (stop.Register(source.Dispose))
                {
                    long done = 0;
                    int read;
                    while ((read = source.Read(buffer)) > 0)
                    {
                        stop.ThrowIfCancellationRequested();
                        output.Write(buffer, 0, read);
                        progress(item.Size == 0 ? 1 : (double)(done += read) / item.Size);
                    }
                    if (done != item.Size) throw new SealBrokenException();
                    output.Flush(flushToDisk: true);
                }
                File.SetLastWriteTimeUtc(place, item.Created.UtcDateTime);
                File.Move(place, path, overwrite: true);
                good = true;
            }
            catch (ObjectDisposedException) when (stop.IsCancellationRequested)
            {
                throw new OperationCanceledException(stop);
            }
            finally
            {
                CryptographicOperations.ZeroMemory(buffer);
                if (!good) Erase(place);
            }
        }, CancellationToken.None).ConfigureAwait(false);
    }

    private static void Erase(string path)
    {
        try
        {
            File.Delete(path);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            ErrorLog.Write("Недописанная копия", e);
        }
    }
}
