using System.Buffers.Binary;
using System.Text.Encodings.Web;
using System.Text.Json;
using System.Text.Json.Serialization;
using MediaSafe.Crypto;

namespace MediaSafe.Vault;

public enum ItemType
{
    [JsonStringEnumMemberName("photo")] Photo,
    [JsonStringEnumMemberName("video")] Video,
    [JsonStringEnumMemberName("audio")] Audio,
    [JsonStringEnumMemberName("file")] File,
}

/// <summary>Запись архива. Чтобы изменить её, отправляется новая карточка с большим номером правки.</summary>
public abstract record Card
{
    public required string Id { get; set; }
    public int Rev { get; set; } = 1;

    /// <summary>Когда сделана эта правка.</summary>
    public DateTimeOffset At { get; set; }

    /// <summary>Поля, которых эта версия программы не знает. Они переживают любую правку.</summary>
    [JsonExtensionData] public Dictionary<string, JsonElement>? Other { get; set; }
}

/// <summary>Материал: фото, видео, звук или другой файл.</summary>
public sealed record ItemCard : Card
{
    /// <summary>Так помечено текстовое сообщение. Сам текст лежит и внутри, и в комментарии.</summary>
    public const string NoteMime = "text/x-mediasafe-note", NoteName = "Сообщение.txt";

    [JsonIgnore] public bool IsNote => Mime == NoteMime;

    /// <summary>Длиннее сообщения не бывают, как и в самом Telegram.</summary>
    public const int LongestNote = 4096;

    /// <summary>Делит длинный текст на сообщения. Знак, который занимает две буквы, пополам не режется.</summary>
    public static IEnumerable<string> PartsOf(string text)
    {
        for (var from = 0; from < text.Length;)
        {
            var to = Math.Min(from + LongestNote, text.Length);
            if (to < text.Length && char.IsHighSurrogate(text[to - 1])) to--;
            yield return text[from..to];
            from = to;
        }
    }

    public string Kind { get; set; } = "item";
    public required string Name { get; set; }
    public ItemType Type { get; set; } = ItemType.File;
    public string Mime { get; set; } = "application/octet-stream";
    public long Size { get; set; }
    public int Parts { get; set; } = 1;

    /// <summary>По сколько открытых байтов в каждой части, кроме последней.</summary>
    public long Part { get; set; } = SealedFormat.PartSize;

    /// <summary>Когда снято или создано.</summary>
    public DateTimeOffset Created { get; set; }

    /// <summary>
    /// Когда материал добавили в архив. От правок не меняется. У карточек первой версии программы этого поля
    /// нет, но пока их не правили, оно совпадает с <see cref="Card.At"/>.
    /// </summary>
    public DateTimeOffset? Added { get; set; }

    [JsonIgnore] public DateTimeOffset AddedAt => Added ?? At;

    /// <summary>Номер категории. Пустой, если материал ни в одной не лежит.</summary>
    public string Category { get; set; } = "";

    public string Comment { get; set; } = "";
    public int Width { get; set; }
    public int Height { get; set; }
    public double Seconds { get; set; }

    /// <summary>Отпечаток оригинала с ключом архива: по нему видны повторы, а без ключа он ничего не говорит.</summary>
    public string Print { get; set; } = "";

    /// <summary>Сколько байт занимает миниатюра.</summary>
    public int Thumb { get; set; }
}

/// <summary>Категория внутри группы.</summary>
public sealed record CategoryCard : Card
{
    public string Kind { get; set; } = "category";
    public required string Name { get; set; }
    public int Order { get; set; }

    /// <summary>Эмодзи на кружке категории.</summary>
    public string? Icon { get; set; }

    /// <summary>Сколько байт занимает картинка категории. Она лежит в карточке там же, где у материала миниатюра.</summary>
    public int Thumb { get; set; }

    /// <summary>Категорию удалили. Её материалы остаются в архиве без категории.</summary>
    public bool Gone { get; set; }
}

/// <summary>Запасная группа архива: в неё копируется каждый файл на случай, если в основной что-то удалят случайно.</summary>
public sealed record ReserveCard : Card
{
    /// <summary>Запасная группа у архива одна, поэтому и номер у карточки всегда этот.</summary>
    public const string Only = "reserve";

    public string Kind { get; set; } = "reserve";
    public long Chat { get; set; }

    /// <summary>Страховку отключили.</summary>
    public bool Gone { get; set; }
}

[JsonSourceGenerationOptions(PropertyNamingPolicy = JsonKnownNamingPolicy.CamelCase, DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull)]
[JsonSerializable(typeof(ItemCard))]
[JsonSerializable(typeof(CategoryCard))]
[JsonSerializable(typeof(ReserveCard))]
internal sealed partial class CardJson : JsonSerializerContext
{
    /// <summary>Русские буквы пишутся как есть: так карточка занимает вдвое меньше.</summary>
    public static CardJson Relaxed { get; } = new(new JsonSerializerOptions
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull,
        Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping,
        Converters = { new JsonStringEnumConverter<ItemType>() },
    });
}

/// <summary>Карточка как файл: длина записи, запись, миниатюра и нули до круглого размера, а поверх всего шифр.</summary>
public static class CardFile
{
    /// <summary>Размер кратен этому числу, чтобы по нему нельзя было отличить короткий комментарий от длинного.</summary>
    public const int Block = 16 * 1024;

    /// <summary>Больше карточек не бывает. Предел не даёт подсунуть вместо неё огромный файл.</summary>
    public const int Largest = 1 << 20;

    public static byte[] Pack(Card card, ReadOnlySpan<byte> thumb, DocName name, ReadOnlySpan<byte> key)
    {
        var json = card switch
        {
            ItemCard item => JsonSerializer.SerializeToUtf8Bytes(item with { Thumb = thumb.Length }, CardJson.Relaxed.ItemCard),
            CategoryCard category => JsonSerializer.SerializeToUtf8Bytes(category with { Thumb = thumb.Length }, CardJson.Relaxed.CategoryCard),
            ReserveCard reserve => JsonSerializer.SerializeToUtf8Bytes(reserve, CardJson.Relaxed.ReserveCard),
            _ => throw new ArgumentException("Незнакомая карточка", nameof(card)),
        };
        var size = 4 + json.Length + thumb.Length;
        if (SealedFormat.SealedLength(size + Block) > Largest) throw new ArgumentException("Карточка слишком большая", nameof(card));
        var plain = new byte[(size + Block - 1) / Block * Block];
        BinaryPrimitives.WriteInt32BigEndian(plain, json.Length);
        json.CopyTo(plain, 4);
        thumb.CopyTo(plain.AsSpan(4 + json.Length));
        return Sealer.Seal(plain, key, name.Bound());
    }

    /// <summary>Null, если карточка не такая, какие понимает эта версия.</summary>
    /// <exception cref="SealBrokenException">Карточка испорчена или зашифрована другим ключом.</exception>
    public static (Card Card, byte[] Thumb)? Unpack(ReadOnlySpan<byte> data, DocName name, ReadOnlySpan<byte> key)
    {
        if (data.Length > Largest) throw new SealBrokenException();
        var plain = Opener.Open(data, key, name.Bound());
        if (plain.Length < 4) return null;
        var length = BinaryPrimitives.ReadInt32BigEndian(plain);
        if (length < 0 || length > plain.Length - 4) return null;
        var json = plain.AsSpan(4, length);
        try
        {
            var reader = new Utf8JsonReader(json);
            using var document = JsonDocument.ParseValue(ref reader);
            switch (document.RootElement.TryGetProperty("kind", out var kind) ? kind.GetString() : null)
            {
                case "item" when JsonSerializer.Deserialize(json, CardJson.Relaxed.ItemCard) is { } item:
                    return (item, Picture(item.Thumb));
                case "category" when JsonSerializer.Deserialize(json, CardJson.Relaxed.CategoryCard) is { } category:
                    return (category, Picture(category.Thumb));
                case "reserve" when JsonSerializer.Deserialize(json, CardJson.Relaxed.ReserveCard) is { } reserve:
                    return (reserve, []);
                default:
                    return null;
            }

            byte[] Picture(int size) => size > 0 && size <= plain.Length - 4 - length ? plain.AsSpan(4 + length, size).ToArray() : [];
        }
        catch (JsonException)
        {
            return null;
        }
    }
}
