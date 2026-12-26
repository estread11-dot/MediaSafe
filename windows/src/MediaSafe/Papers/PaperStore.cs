using System.Collections.Immutable;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using MediaSafe.Media;
using MediaSafe.Storage;

namespace MediaSafe.Papers;

/// <summary>Что Telegram предложил в прошлый раз.</summary>
public sealed record PaperOffer
{
    /// <summary>Классический светлый узор. Null, пока Telegram его не прислал.</summary>
    public Paper? Classic { get; set; }

    public ImmutableArray<Paper> Papers { get; set; } = [];
}

/// <summary>Фоны на диске: список, маленькие картинки для галереи и сами рисунки. Всё, что здесь лежит, видно и без интернета.</summary>
public sealed class PaperStore
{
    private const int LongestSide = 2560;
    private const string Small = ".small", Sealed = ".bin";

    private readonly Lock writing = new();
    private readonly ICipher cipher;
    private readonly string list;
    private readonly string offered;
    private readonly string mine;

    public PaperStore(string folder, ICipher cipher)
    {
        this.cipher = cipher;
        (list, offered, mine) = (Path.Combine(folder, "list.json"), Path.Combine(folder, "telegram"), Path.Combine(folder, "mine"));
        Offer = Read();
    }

    public PaperOffer Offer { get; private set; }

    /// <summary>Картинки пользователя, новые первыми.</summary>
    public IReadOnlyList<Paper> Mine => !Directory.Exists(mine) ? [] : [.. new DirectoryInfo(mine).GetFiles("*" + Sealed).OrderByDescending(file => file.CreationTimeUtc)
        .Select(file => new Paper { Id = Path.GetFileNameWithoutExtension(file.Name), Kind = PaperKind.Image, Mine = true })];

    public void Remember(PaperOffer offer)
    {
        lock (writing) SafeFile.Write(list, JsonSerializer.SerializeToUtf8Bytes(offer, StorageJson.Default.PaperOffer));
        Offer = offer;
    }

    /// <summary>Файл с рисунком или null, если его на диске нет.</summary>
    public PaperFile? FileOf(Paper paper, bool small = false)
    {
        var path = PathOf(paper, small);
        return File.Exists(path) ? new PaperFile(path, paper.Mine ? cipher : null) : null;
    }

    public PaperFile Keep(Paper paper, byte[] content, bool small)
    {
        var path = PathOf(paper, small);
        SafeFile.Write(path, content);
        return new PaperFile(path);
    }

    public void Drop(Paper paper) => File.Delete(PathOf(paper, small: false));

    /// <summary>
    /// Копирует картинку к себе: с исходным файлом потом может случиться что угодно. Копия шифруется средствами
    /// Windows. Null, если это не картинка.
    /// </summary>
    public Paper? Add(string picture)
    {
        byte[] copy;
        try
        {
            using var file = new FileStream(picture, FileMode.Open, FileAccess.Read, FileShare.Read);
            copy = Photos.ToJpeg(Photos.Open(file, LongestSide), quality: 90);
        }
        catch (PhotoUnreadableException)
        {
            return null;
        }
        var paper = new Paper { Id = Guid.NewGuid().ToString("n"), Kind = PaperKind.Image, Mine = true };
        SafeFile.Write(PathOf(paper, small: false), cipher.Protect(copy));
        return paper;
    }

    /// <summary>Имена приходят извне, поэтому в названия файлов попадают только их отпечатки.</summary>
    private string PathOf(Paper paper, bool small) => paper.Mine
        ? Path.Combine(mine, Path.GetFileName(paper.Id) + Sealed)
        : Path.Combine(offered, Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes(paper.Id)))[..32] + (small ? Small : ""));

    private PaperOffer Read()
    {
        try
        {
            return JsonSerializer.Deserialize(File.ReadAllBytes(list), StorageJson.Default.PaperOffer) ?? new PaperOffer();
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or JsonException)
        {
            // Списка ещё нет, или он испортился. Telegram пришлёт его снова.
            return new PaperOffer();
        }
    }
}
