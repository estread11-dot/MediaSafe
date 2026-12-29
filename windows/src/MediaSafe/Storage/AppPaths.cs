namespace MediaSafe.Storage;

/// <summary>Где программа хранит своё. Всё, что связано с архивом, лежит здесь зашифрованным.</summary>
public sealed record AppPaths(string Home)
{
    /// <summary>Тема, размер кеша и другие несекретные настройки.</summary>
    public string Options => Path.Combine(Home, "settings.json");

    /// <summary>api_id, api_hash и ключ сеанса Telegram.</summary>
    public string Secrets => Path.Combine(Home, "secrets.bin");

    /// <summary>Главный ключ архива, завёрнутый паролем.</summary>
    public string Key => Path.Combine(Home, "key.bin");

    public string Catalog => Path.Combine(Home, "catalog.bin");

    /// <summary>Недописанные сообщения.</summary>
    public string Typed => Path.Combine(Home, "typed.bin");

    /// <summary>Файлы, которые пользователь выбрал, а программа ещё не зашифровала.</summary>
    public string Import => Path.Combine(Home, "import.bin");

    /// <summary>Какая папка на компьютере какой категории принадлежит.</summary>
    public string Folders => Path.Combine(Home, "folders.bin");

    public string Queue => Path.Combine(Home, "queue");
    public string Cache => Path.Combine(Home, "cache");
    public string Account => Path.Combine(Home, "account");

    /// <summary>Обои окна.</summary>
    public string Papers => Path.Combine(Home, "papers");

    public string Errors => Path.Combine(Home, "errors.log");

    public static AppPaths Default { get; } = new(
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "MediaSafe"));
}

public static class SafeFile
{
    /// <summary>Записывает файл целиком или не трогает прежний: оборваться посередине запись не может.</summary>
    public static void Write(string path, ReadOnlySpan<byte> content)
    {
        Directory.CreateDirectory(Path.GetDirectoryName(path)!);
        var temp = path + ".new";
        using (var file = new FileStream(temp, FileMode.Create, FileAccess.Write, FileShare.None))
        {
            file.Write(content);
            file.Flush(flushToDisk: true);
        }
        File.Move(temp, path, overwrite: true);
    }
}
