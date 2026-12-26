using System.Buffers.Binary;
using System.Text;
using MediaSafe.Crypto;
using MediaSafe.Storage;
using MediaSafe.Vault;

namespace MediaSafe.Tests;

/// <summary>Запись, в которой чего-то нет: её сделала другая версия программы.</summary>
public sealed class JsonTests
{
    [Fact]
    public void Missing_settings_keep_their_usual_values()
    {
        var path = Path.Combine(Path.GetTempPath(), $"settings-{Guid.NewGuid():n}.json");
        File.WriteAllText(path, """{ "Volume": 0.3 }""");
        try
        {
            Assert.Equal(new Options { Volume = 0.3 }, new OptionsStore(path).Current);
        }
        finally
        {
            File.Delete(path);
        }
    }

    [Fact]
    public void A_card_without_some_fields_is_read_with_usual_values()
    {
        var card = Assert.IsType<ItemCard>(Read("""{ "kind": "item", "id": "1", "name": "Лиса.jpg", "size": 5 }"""));
        Assert.Equal(("", "", "", 1, 1), (card.Comment, card.Category, card.Print, card.Rev, card.Parts));
        Assert.Equal((ItemType.File, new ItemCard { Id = "", Name = "" }.Part, "application/octet-stream"), (card.Type, card.Part, card.Mime));
        var category = Assert.IsType<CategoryCard>(Read("""{ "kind": "category", "id": "1", "name": "Лисы" }"""));
        Assert.Equal((1, false), (category.Rev, category.Gone));
    }

    private static Card Read(string json)
    {
        using var key = ArchiveKey.Create();
        var name = DocName.Card(DocName.NewId());
        var text = Encoding.UTF8.GetBytes(json);
        var plain = new byte[CardFile.Block];
        BinaryPrimitives.WriteInt32BigEndian(plain, text.Length);
        text.CopyTo(plain, 4);
        return CardFile.Unpack(Sealer.Seal(plain, key.For(KeyPurpose.Card), name.Bound()), name, key.For(KeyPurpose.Card))!.Value.Card;
    }
}
