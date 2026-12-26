using MediaSafe.Vault;

namespace MediaSafe.Media;

/// <summary>Вид файла по его расширению.</summary>
public static class Kinds
{
    private static readonly Dictionary<string, (ItemType Type, string Mime)> Known = new(StringComparer.OrdinalIgnoreCase)
    {
        [".jpg"] = (ItemType.Photo, "image/jpeg"), [".jpeg"] = (ItemType.Photo, "image/jpeg"), [".png"] = (ItemType.Photo, "image/png"),
        [".webp"] = (ItemType.Photo, "image/webp"), [".gif"] = (ItemType.Photo, "image/gif"), [".bmp"] = (ItemType.Photo, "image/bmp"),
        [".tif"] = (ItemType.Photo, "image/tiff"), [".tiff"] = (ItemType.Photo, "image/tiff"), [".heic"] = (ItemType.Photo, "image/heic"),
        [".heif"] = (ItemType.Photo, "image/heif"), [".avif"] = (ItemType.Photo, "image/avif"),

        [".mp4"] = (ItemType.Video, "video/mp4"), [".m4v"] = (ItemType.Video, "video/mp4"), [".mov"] = (ItemType.Video, "video/quicktime"),
        [".3gp"] = (ItemType.Video, "video/3gpp"), [".mkv"] = (ItemType.Video, "video/x-matroska"), [".webm"] = (ItemType.Video, "video/webm"),
        [".avi"] = (ItemType.Video, "video/x-msvideo"), [".wmv"] = (ItemType.Video, "video/x-ms-wmv"), [".mpg"] = (ItemType.Video, "video/mpeg"),
        [".mpeg"] = (ItemType.Video, "video/mpeg"), [".mts"] = (ItemType.Video, "video/mp2t"), [".m2ts"] = (ItemType.Video, "video/mp2t"),

        [".mp3"] = (ItemType.Audio, "audio/mpeg"), [".m4a"] = (ItemType.Audio, "audio/mp4"), [".aac"] = (ItemType.Audio, "audio/aac"),
        [".flac"] = (ItemType.Audio, "audio/flac"), [".wav"] = (ItemType.Audio, "audio/wav"), [".wma"] = (ItemType.Audio, "audio/x-ms-wma"),
        [".ogg"] = (ItemType.Audio, "audio/ogg"), [".opus"] = (ItemType.Audio, "audio/ogg"), [".amr"] = (ItemType.Audio, "audio/amr"),

        [".pdf"] = (ItemType.File, "application/pdf"), [".txt"] = (ItemType.File, "text/plain"), [".zip"] = (ItemType.File, "application/zip"),
    };

    public static (ItemType Type, string Mime) Of(string path) => Known.GetValueOrDefault(Path.GetExtension(path), (ItemType.File, "application/octet-stream"));

    /// <summary>Расширения фото, видео и звука для окна выбора файлов.</summary>
    public static IEnumerable<string> Extensions(ItemType type) => Known.Where(kind => kind.Value.Type == type).Select(kind => kind.Key);
}
