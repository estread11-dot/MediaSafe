using MediaSafe.Storage;
using MediaSafe.Crypto;
using MediaSafe.Vault;

namespace MediaSafe.Work;

/// <summary>
/// Копии файлов из Telegram, чтобы не скачивать их снова. Лежат точно такими же, какими пришли, то есть
/// зашифрованными. Когда места становится больше разрешённого, первым уходит то, что дольше не открывали.
/// </summary>
public sealed class Cache(string folder, Func<long> limit)
{
    /// <summary>Убираем с запасом, чтобы не заниматься этим после каждого куска.</summary>
    private const double Enough = 0.9;

    private static readonly TimeSpan TouchEvery = TimeSpan.FromMinutes(5);

    private readonly Lock gate = new();
    private long size = -1;

    /// <summary>Сколько места занято.</summary>
    public long Size
    {
        get
        {
            lock (gate) return size < 0 ? size = Files().Sum(file => file.Length) : size;
        }
    }

    /// <summary>Кусок шифротекста или null, если его здесь нет.</summary>
    public byte[]? Read(DocName name, int segment)
    {
        lock (gate)
        {
            if (Bytes(PartPath(name, segment)) is { } part) return part;
            var whole = WholePath(name);
            if (!File.Exists(whole)) return null;
            try
            {
                using var file = new FileStream(whole, FileMode.Open, FileAccess.Read, FileShare.Read);
                var start = (long)segment * SealedFormat.Segment;
                if (start >= file.Length) return null;
                file.Position = start;
                var data = new byte[Math.Min(SealedFormat.Segment, file.Length - start)];
                file.ReadExactly(data);
                Touch(whole);
                return data;
            }
            catch (IOException)
            {
                return null;
            }
        }
    }

    /// <summary>Лежит ли здесь файл целиком: одним куском или по частям.</summary>
    public bool Has(DocName name, long length)
    {
        lock (gate)
            return new FileInfo(WholePath(name)) is { Exists: true } whole && whole.Length == length
                || Enumerable.Range(0, (int)((length + SealedFormat.Segment - 1) / SealedFormat.Segment)).All(segment => File.Exists(PartPath(name, segment)));
    }

    /// <summary>Лежит ли здесь один этот кусок.</summary>
    public bool Has(DocName name, int segment)
    {
        lock (gate) return File.Exists(PartPath(name, segment)) || File.Exists(WholePath(name));
    }

    public void Write(DocName name, int segment, ReadOnlySpan<byte> data) => Keep(PartPath(name, segment), data);

    /// <summary>Небольшой файл целиком: так хранятся карточки.</summary>
    public byte[]? Read(DocName name) => Read(name, 0);

    public void Write(DocName name, ReadOnlySpan<byte> data) => Keep(PartPath(name, 0), data);

    /// <summary>Забирает к себе готовый файл: он только что отправлен, и скачивать его незачем.</summary>
    public void Adopt(DocName name, string path)
    {
        var length = new FileInfo(path).Length;
        if (length > limit() / 2)
        {
            File.Delete(path);
            return;
        }
        lock (gate)
        {
            var place = WholePath(name);
            Directory.CreateDirectory(Path.GetDirectoryName(place)!);
            File.Move(path, place, overwrite: true);
            if (size >= 0) size += length;
        }
        Trim();
    }

    /// <summary>Кусок оказался испорченным. Правда, если он был здесь и его стоит скачать заново.</summary>
    public bool Discard(DocName name, int segment)
    {
        lock (gate)
        {
            var had = Erase(PartPath(name, segment));
            return Erase(WholePath(name)) || had;
        }
    }

    /// <summary>Убирает всё, что относится к файлу.</summary>
    public void Forget(DocName name)
    {
        lock (gate)
        {
            var place = WholePath(name);
            if (!Directory.Exists(Path.GetDirectoryName(place))) return;
            foreach (var file in Directory.EnumerateFiles(Path.GetDirectoryName(place)!, Path.GetFileNameWithoutExtension(place) + ".*")) Erase(file);
        }
    }

    /// <summary>Очищает кеш. В Telegram при этом всё остаётся.</summary>
    public void Clear()
    {
        lock (gate)
        {
            foreach (var file in Files()) Erase(file.FullName);
            size = -1;
        }
    }

    /// <summary>Освобождает место, если занято больше разрешённого.</summary>
    public void Trim()
    {
        var most = limit();
        lock (gate)
        {
            if (Size <= most) return;
            foreach (var file in Files().OrderBy(file => file.LastWriteTimeUtc))
            {
                if (size <= most * Enough) break;
                Erase(file.FullName);
            }
        }
    }

    /// <summary>Отдаёт место: на диске оно понадобилось для более важного.</summary>
    public void Shrink(long bytes)
    {
        lock (gate)
        {
            var goal = Math.Max(0, Size - bytes);
            foreach (var file in Files().OrderBy(file => file.LastWriteTimeUtc))
            {
                if (size <= goal) break;
                Erase(file.FullName);
            }
        }
    }

    private void Keep(string path, ReadOnlySpan<byte> data)
    {
        lock (gate)
        {
            try
            {
                var before = File.Exists(path) ? new FileInfo(path).Length : 0;
                SafeFile.Write(path, data);
                if (size >= 0) size += data.Length - before;
            }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException)
            {
                // Без кеша всё работает, просто файл скачается ещё раз.
                ErrorLog.Write("Кеш", e);
                return;
            }
        }
        Trim();
    }

    private static byte[]? Bytes(string path)
    {
        if (!File.Exists(path)) return null;
        try
        {
            var data = File.ReadAllBytes(path);
            Touch(path);
            return data;
        }
        catch (IOException)
        {
            return null;
        }
    }

    /// <summary>Отмечает, что файлом пользовались: такие уходят из кеша последними.</summary>
    private static void Touch(string path)
    {
        try
        {
            if (DateTime.UtcNow - File.GetLastWriteTimeUtc(path) > TouchEvery) File.SetLastWriteTimeUtc(path, DateTime.UtcNow);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
        }
    }

    private bool Erase(string path)
    {
        try
        {
            var file = new FileInfo(path);
            if (!file.Exists) return false;
            var length = file.Length;
            file.Delete();
            if (size >= 0) size -= length;
            return true;
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            return false;
        }
    }

    private IEnumerable<FileInfo> Files() => Directory.Exists(folder) ? new DirectoryInfo(folder).EnumerateFiles("*", SearchOption.AllDirectories).ToList() : [];

    private string PartPath(DocName name, int segment) => Path.Combine(folder, name.Id[..2], $"{Path.GetFileNameWithoutExtension(name.ToString())}.{(name.IsCard ? "card" : segment)}");
    private string WholePath(DocName name) => Path.Combine(folder, name.Id[..2], $"{Path.GetFileNameWithoutExtension(name.ToString())}.all");
}
