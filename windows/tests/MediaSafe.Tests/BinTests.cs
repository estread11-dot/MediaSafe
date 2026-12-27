using MediaSafe.Files;

namespace MediaSafe.Tests;

/// <summary>Настоящая Корзина Windows. Проверка кладёт в неё только свои файлы и сама же их оттуда убирает.</summary>
public sealed class BinTests : IDisposable
{
    private readonly string home = Directory.CreateTempSubdirectory("safe-bin-").FullName;

    private string Put(string name)
    {
        var path = Path.Combine(home, name);
        File.WriteAllText(path, "учебный файл");
        return path;
    }

    private static FileStamp StampOf(string path)
    {
        using var guard = FileGuard.TryOpen(path)!;
        return guard.Stamp;
    }

    public void Dispose() => Directory.Delete(home, recursive: true);

    [Fact]
    public void A_file_goes_to_the_bin_and_can_be_found_there()
    {
        var path = Put("Лиса.txt");
        var place = RecycleBin.Move(path).Place;
        Assert.False(File.Exists(path));
        Assert.Contains("$Recycle.Bin", place, StringComparison.OrdinalIgnoreCase);
        Assert.Equal("учебный файл", File.ReadAllText(place!));
        File.Delete(place!);
        // Рядом лежит запись о том, откуда файл взялся.
        File.Delete(Path.Combine(Path.GetDirectoryName(place)!, "$I" + Path.GetFileName(place)![2..]));
    }

    /// <summary>У сетевой папки Корзины нет. Windows молча стёрла бы файл совсем.</summary>
    [Fact]
    public void Where_there_is_no_bin_the_file_stays()
    {
        var path = Put("Лиса.txt");
        var distant = $@"\\localhost\{path[0]}${path[2..]}";
        if (!File.Exists(distant)) return;
        Assert.Equal(EraseResult.NoBin, Eraser.Erase(distant, StampOf(distant), toBin: true));
        Assert.Equal("учебный файл", File.ReadAllText(path));
    }

    [Fact]
    public void A_file_open_elsewhere_or_changed_is_not_touched()
    {
        var path = Put("Лиса.txt");
        var stamp = StampOf(path);
        using (new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read)) Assert.Equal(EraseResult.Refused, Eraser.Erase(path, stamp, toBin: true));
        File.AppendAllText(path, "!");
        Assert.Equal(EraseResult.Different, Eraser.Erase(path, stamp, toBin: true));
        Assert.True(File.Exists(path));
        File.Delete(path);
        Assert.Equal(EraseResult.AlreadyGone, Eraser.Erase(path, stamp, toBin: true));
    }
}
