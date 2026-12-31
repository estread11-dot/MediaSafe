using MediaSafe.Storage;

namespace MediaSafe.Files;

/// <summary>Где можно держать папки архива.</summary>
public static class Places
{
    /// <summary>Личная папка пользователя, но не «Документы» и не «Изображения»: их Windows часто копирует в облако.</summary>
    public static string DefaultRoot => Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), AppInfo.Name);

    /// <summary>Папка облака, внутри которой лежит эта. Пустая, если ни в какой: до шифрования файлы не должны никуда уйти.</summary>
    public static string CloudOf(string folder)
    {
        foreach (var name in new[] { "OneDrive", "OneDriveConsumer", "OneDriveCommercial" })
            if (Environment.GetEnvironmentVariable(name) is { Length: > 0 } cloud && IsInside(folder, cloud)) return "OneDrive";
        string[] known = ["OneDrive", "Dropbox", "Google Drive", "Google Диск", "Мой диск", "My Drive", "YandexDisk", "Yandex.Disk", "Яндекс.Диск", "iCloudDrive", "Mail.Ru Cloud"];
        return Path.GetFullPath(folder).Split(Path.DirectorySeparatorChar).FirstOrDefault(part => known.Any(cloud => part.StartsWith(cloud, StringComparison.OrdinalIgnoreCase))) ?? "";
    }

    /// <summary>Почему папку выбирать нельзя. Null, если можно.</summary>
    public static string? Refusal(string folder)
    {
        var full = Path.TrimEndingDirectorySeparator(Path.GetFullPath(folder));
        if (Path.GetPathRoot(full) == full + Path.DirectorySeparatorChar || Path.GetPathRoot(full) == full) return "Весь диск выбрать нельзя. Создайте на нём отдельную папку.";
        var forbidden = new[] { Environment.SpecialFolder.Windows, Environment.SpecialFolder.ProgramFiles, Environment.SpecialFolder.ProgramFilesX86, Environment.SpecialFolder.ApplicationData, Environment.SpecialFolder.LocalApplicationData }
            .Select(Environment.GetFolderPath).Where(place => place.Length > 0);
        if (forbidden.Any(place => IsInside(full, place))) return "Это папка Windows или программ. Выберите другую.";
        if (string.Equals(full, Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), StringComparison.OrdinalIgnoreCase)) return "Это ваша личная папка целиком. Создайте внутри неё отдельную.";
        return CloudOf(full) is { Length: > 0 } cloud ? $"Эта папка попадает в облако ({cloud}), и файлы ушли бы туда незашифрованными. Выберите другую." : null;
    }

    /// <summary>Отказ, если две папки лежат одна внутри другой. Null, если они друг другу не мешают.</summary>
    public static string? Clash(string folder, string? other, string refusal) => other is { Length: > 0 } && (IsInside(folder, other) || IsInside(other, folder)) ? refusal : null;

    public static bool IsInside(string folder, string place) =>
        (Path.TrimEndingDirectorySeparator(folder) + "\\").StartsWith(Path.TrimEndingDirectorySeparator(place) + "\\", StringComparison.OrdinalIgnoreCase);
}
