using System.Security.Cryptography;
using MediaSafe.Crypto;
using MediaSafe.Storage;
using MediaSafe.Vault;

namespace MediaSafe.Work;

/// <summary>
/// Сохраняет обычную, расшифрованную копию туда, куда указал пользователь, или в папку открытых видео, если он сказал
/// видео доверять. Больше нигде программа открытых файлов не пишет, и сама этого никогда не делает.
/// </summary>
public sealed class Saver(Originals originals)
{
    private const int Portion = 1 << 20;

    /// <summary>Через столько написанного долгая копия сбрасывается на диск по-настоящему.</summary>
    private const int Step = 8 << 20;

    /// <param name="chatId">Группа.</param>
    /// <param name="item">Материал.</param>
    /// <param name="path">Куда.</param>
    /// <param name="progress">Какая часть готова.</param>
    /// <param name="stop">Прекратить.</param>
    /// <param name="isPatient">Дело долгое: прерванная копия остаётся и в следующий раз продолжится. Мимо кеша, чтобы не вытеснить из него всё остальное.</param>
    /// <exception cref="SealBrokenException">Файл повреждён. Недописанная копия стёрта.</exception>
    public async Task Save(long chatId, ItemCard item, string path, Action<double> progress, CancellationToken stop, bool isPatient = false)
    {
        var place = path + ".part";
        await Task.Run(() =>
        {
            var buffer = GC.AllocateUninitializedArray<byte>(Portion, pinned: true);
            var isNeeded = isPatient;
            try
            {
                using (var output = new FileStream(place, isPatient ? FileMode.OpenOrCreate : FileMode.Create, FileAccess.Write, FileShare.None, 1))
                using (var source = originals.Open(chatId, item, isPassing: isPatient))
                using (stop.Register(source.Dispose))
                {
                    // Если компьютер выключился внезапно, в конце файла вместо данных бывают нули. Но всё до последнего полного
                    // шага точно на диске: следующий начинается только после сброса.
                    var done = output.Length > item.Size ? 0 : Math.Max(0, output.Length - 1) / Step * Step;
                    output.SetLength(done);
                    (output.Position, source.Position) = (done, done);
                    int read;
                    while ((read = source.Read(buffer.AsSpan(0, (int)Math.Min(Portion, Step - done % Step)))) > 0)
                    {
                        stop.ThrowIfCancellationRequested();
                        output.Write(buffer, 0, read);
                        progress(item.Size == 0 ? 1 : (double)(done += read) / item.Size);
                        if (isPatient && done % Step == 0) output.Flush(flushToDisk: true);
                    }
                    if (done != item.Size) throw new SealBrokenException();
                    output.Flush(flushToDisk: true);
                }
                // Сброс на диск занимает секунды, и за это время от файла могли отказаться.
                stop.ThrowIfCancellationRequested();
                File.SetLastWriteTimeUtc(place, item.Created.UtcDateTime);
                File.Move(place, path, overwrite: !isPatient);
                isNeeded = true;
            }
            catch (ObjectDisposedException) when (stop.IsCancellationRequested)
            {
                throw new OperationCanceledException(stop);
            }
            catch (SealBrokenException)
            {
                isNeeded = false;
                throw;
            }
            finally
            {
                CryptographicOperations.ZeroMemory(buffer);
                if (!isNeeded) Erase(place);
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
