namespace MediaSafe.Storage;

/// <summary>Где программа хранит своё. Всё, что связано с архивом, лежит здесь зашифрованным.</summary>
public sealed record AppPaths(string Home)
{
    /// <summary>Папка для видео, которым доверяют. В отличие от остального, они лежат в ней незашифрованными.</summary>
    public const string OpenedName = "Открытые видео МедиаСейфа";

    /// <summary>Где эта папка, пока не выбрали другое место.</summary>
    public string Opened { get; init; } = Path.Combine(Home, OpenedName);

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

    /// <summary>Какие видео лежат на диске открытыми.</summary>
    public string Trusted => Path.Combine(Home, "trusted.bin");

    public string Queue => Path.Combine(Home, "queue");
    public string Cache => Path.Combine(Home, "cache");
    public string Account => Path.Combine(Home, "account");

    /// <summary>Обои окна.</summary>
    public string Papers => Path.Combine(Home, "papers");

    /// <summary>Сюда скачивается установщик новой версии.</summary>
    public string Update => Path.Combine(Home, "update");

    public string Errors => Path.Combine(Home, "errors.log");

    public static AppPaths Default { get; } = new(
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "MediaSafe"))
    {
        // На виду, в личной папке пользователя. В «Видео» и «Документы» заглядывает облако, а сюда нет.
        Opened = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), OpenedName),
    };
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
