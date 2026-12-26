using MediaSafe.Vault;

namespace MediaSafe.Media;

/// <summary>Что удалось узнать о файле до шифрования.</summary>
public sealed record MediaFacts
{
    public ItemType Type { get; init; } = ItemType.File;
    public string Mime { get; init; } = "application/octet-stream";
    public int Width { get; init; }
    public int Height { get; init; }
    public double Seconds { get; init; }

    /// <summary>Когда снято, если это записано в самом файле.</summary>
    public DateTimeOffset? Taken { get; init; }

    /// <summary>Миниатюра JPEG. Пустая, если показать нечего.</summary>
    public byte[] Thumb { get; init; } = [];
}

public interface IMediaProbe
{
    Task<MediaFacts> Look(string path, CancellationToken stop);
}
